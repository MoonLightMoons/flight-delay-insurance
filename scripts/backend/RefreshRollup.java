import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.util.*;

/** 在仓库根目录执行。默认跳过已提交月份，指定 YYYY-MM 重算该月。 */
class RefreshRollup {
    static void execute(Statement sql, String script) throws SQLException {
        for (String query : script.split(";")) {
            if (!query.isBlank()) sql.execute(query);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length>1) throw new IllegalArgumentException("usage: RefreshRollup.java [YYYY-MM]");
        YearMonth refresh = args.length==0 ? null : YearMonth.parse(args[0]);
        if (refresh!=null && (refresh.getYear()<2024 || refresh.getYear()>2025))
            throw new IllegalArgumentException("2024-01 .. 2025-12");
        var config = new Properties();
        if (Files.exists(Path.of(".env"))) {
            try (var input=Files.newBufferedReader(Path.of(".env"))) { config.load(input); }
        }
        for (String key : List.of("DB_URL","DB_USERNAME","DB_PASSWORD")) {
            if (System.getenv(key)!=null) config.setProperty(key,System.getenv(key));
        }
        String url=config.getProperty("DB_URL","");
        if (!url.matches("jdbc:mysql://.+[?&]sslMode=VERIFY_IDENTITY(&.*)?")) throw new IllegalArgumentException("TLS");
        String[] blocks=Files.readString(Path.of("sql/schema/analytics-rollup.sql")).split("-- 每月|-- 发布");
        try (var db=DriverManager.getConnection(url,config.getProperty("DB_USERNAME"),config.getProperty("DB_PASSWORD"));
             var sql=db.createStatement()) {
            if (!"flight_delay_insurance".equals(db.getCatalog())) throw new IllegalStateException("database");
            try (var lock=sql.executeQuery("SELECT GET_LOCK('flight_delay_insurance.rollup',0),@@read_only")) {
                if (!lock.next() || lock.getInt(1)!=1 || lock.getBoolean(2)) throw new IllegalStateException("lock or read-only");
            }
            db.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            execute(sql,blocks[0]);
            db.setAutoCommit(false);
            try {
                for (int n=0;n<24;n++) {
                    YearMonth month=YearMonth.of(2024,1).plusMonths(n);
                    sql.execute("SET @start=DATE('"+month.atDay(1)+"'),@end=DATE('"+month.plusMonths(1).atDay(1)+"')");
                    if (!month.equals(refresh)) {
                        try (var rows=sql.executeQuery("SELECT 1 FROM analytics_rollup WHERE grain='M' AND flight_date=@start LIMIT 1")) {
                            if (rows.next()) continue;
                        }
                    }
                    execute(sql,blocks[1]);
                    try (var rows=sql.executeQuery("""
                        SELECT COUNT(*),MIN(cnt),MAX(cnt) FROM (
                            SELECT grain,SUM(total) cnt FROM analytics_rollup
                            WHERE flight_date>=@start AND flight_date<@end GROUP BY grain
                        ) counts
                        """)) {
                        rows.next();
                        if (rows.getInt(1)!=3 || rows.getLong(2)!=rows.getLong(3)) throw new IllegalStateException(month.toString());
                        System.out.println(month+" flights="+rows.getLong(2));
                    }
                    db.commit();
                }
                try (var rows=sql.executeQuery("SELECT COUNT(DISTINCT flight_date),SUM(total) FROM analytics_rollup WHERE grain='C'")) {
                    rows.next();
                    if (rows.getInt(1)!=731 || rows.getLong(2)!=14080679) throw new IllegalStateException("BTS snapshot mismatch");
                }
                String[] weather=Files.readString(Path.of("sql/schema/analytics-weather.sql")).split("-- 刷新|-- 发布");
                execute(sql,weather[0]);
                boolean rebuild;
                try (var rows=sql.executeQuery("SELECT COUNT(*) FROM analytics_weather")) {
                    rows.next();
                    rebuild=refresh!=null || rows.getLong(1)==0;
                }
                if (rebuild) execute(sql,weather[1]);
                try (var rows=sql.executeQuery("""
                    SELECT COUNT(*)=(SELECT SUM(weather_events) FROM analytics_rollup WHERE grain='C'),
                           SUM(minutes>120)=(SELECT SUM(severe) FROM analytics_rollup WHERE grain='C')
                    FROM analytics_weather
                    """)) {
                    rows.next();
                    if (!rows.getBoolean(1) || !rows.getBoolean(2)) throw new IllegalStateException("weather mismatch");
                }
                db.commit();
                execute(sql,weather[2]);
                execute(sql,blocks[2]);
            } finally { db.rollback(); }
        } catch (SQLException e) {
            System.err.println(e.getSQLState()+" "+e.getErrorCode());
            throw new IllegalStateException("rollup failed at "+e.getStackTrace()[0]);
        }
    }
}
