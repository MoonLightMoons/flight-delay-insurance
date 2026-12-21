import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;

/** 将 BTS-SIM-500K-V1 旅客绑定到应用账号。数据库仅接收加盐摘要。 */
class ImportPassengers {
    static final int COUNT = 50_000;
    static final int OFFSET = 10_000_000;
    static final Path DIRECTORY = Path.of("local-docs");
    static final String MATCH = """
        SELECT COUNT(*) FROM passenger_import i
        JOIN app_user u ON u.passenger_id=i.passenger_id AND u.username=i.username
        WHERE u.enabled=1 AND u.role_code='PASSENGER' AND BINARY u.password_hash=BINARY i.password_hash
        """;

    static int count(Statement statement, String query) throws SQLException {
        try (var rows = statement.executeQuery(query)) {
            rows.next();
            return rows.getInt(1);
        }
    }

    static void stage(Connection db, Statement sql) throws Exception {
        sql.execute("""
            CREATE TEMPORARY TABLE passenger_import (
                passenger_id BIGINT PRIMARY KEY,
                username VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_as_cs NOT NULL UNIQUE,
                password_hash CHAR(97) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE
            ) ENGINE=InnoDB
            """);
        try (var source = Files.newBufferedReader(DIRECTORY.resolve("旅客账号生成进度.tsv"));
             var list = Files.newBufferedReader(DIRECTORY.resolve("旅客账号.csv"));
             var insert = db.prepareStatement("INSERT INTO passenger_import VALUES(?,?,?)")) {
            list.readLine();
            for (int index=1; index<=COUNT; index++) {
                String line = source.readLine();
                if (line==null) throw new IllegalStateException("生成进度不足 50000 条");
                String[] fields = line.split("\t",-1);
                int passenger = OFFSET + index;
                String user = String.format(Locale.ROOT,"passenger%05d",index);
                if (fields.length!=4 || !fields[0].equals(Integer.toString(passenger)) || !fields[1].equals(user)
                        || !fields[2].matches("P[A-Za-z0-9_-]{24}") || !fields[3].matches("[a-f0-9]{32}[$][a-f0-9]{64}")
                        || !(passenger+","+user+","+fields[2]).equals(list.readLine())) {
                    throw new IllegalStateException("清单不匹配，序号 " + index);
                }
                insert.setInt(1,passenger);
                insert.setString(2,user);
                insert.setString(3,fields[3]);
                insert.addBatch();
                if (index%1000==0) insert.executeBatch();
            }
            if (source.readLine()!=null || list.readLine()!=null) throw new IllegalStateException("清单包含额外行");
        }
    }

    static void register(Connection db, Statement sql) throws SQLException {
        int bound = count(sql,MATCH);
        int names = count(sql,"SELECT COUNT(*) FROM passenger_import i JOIN app_user u USING(username)");
        int passengers = count(sql,"SELECT COUNT(*) FROM passenger_import i JOIN app_user u USING(passenger_id)");
        if (names!=bound || passengers!=bound) throw new IllegalStateException("账号或身份已被占用");
        int eligible = count(sql,"""
            SELECT COUNT(*) FROM passenger_import i
            JOIN passenger p USING(passenger_id) JOIN passenger_wallet w USING(passenger_id)
            WHERE p.status='ACTIVE' AND p.account_ref=CONCAT('BTS-SIM-500K-V1-',i.passenger_id-10000000)
            """);
        if (eligible!=COUNT) throw new IllegalStateException("旅客来源、状态或钱包不匹配");
        int created = sql.executeUpdate("""
            INSERT INTO app_user(username,password_hash,role_code,passenger_id,enabled)
            SELECT i.username,i.password_hash,'PASSENGER',i.passenger_id,1
            FROM passenger_import i JOIN passenger p USING(passenger_id)
            LEFT JOIN app_user u ON u.passenger_id=i.passenger_id
            WHERE u.user_id IS NULL AND p.status='ACTIVE'
            ORDER BY i.passenger_id
            """);
        if (bound+created!=COUNT || count(sql,MATCH)!=COUNT) throw new IllegalStateException("账号核对失败");
        db.commit();
        System.out.println("Created="+created+" existing="+bound+" verified="+COUNT);
    }

    public static void main(String[] args) throws Exception {
        var config = new Properties();
        if (Files.exists(Path.of(".env"))) {
            try (var input=Files.newBufferedReader(Path.of(".env"))) { config.load(input); }
        }
        for (String key : List.of("DB_URL","DB_USERNAME","DB_PASSWORD")) {
            if (System.getenv(key)!=null) config.setProperty(key,System.getenv(key));
        }
        String url=config.getProperty("DB_URL","");
        if (!url.matches("jdbc:mysql://.+[?&]sslMode=VERIFY_IDENTITY(&.*)?")) throw new IllegalArgumentException("TLS");
        var options = new Properties();
        options.setProperty("user",config.getProperty("DB_USERNAME"));
        options.setProperty("password",config.getProperty("DB_PASSWORD"));
        options.setProperty("rewriteBatchedStatements","true");
        try (var db=DriverManager.getConnection(url,options); var sql=db.createStatement()) {
            if (!"flight_delay_insurance".equals(db.getCatalog()) || count(sql,"SELECT @@read_only")!=0)
                throw new IllegalStateException("请检查目标主库");
            if (count(sql,"SELECT GET_LOCK('flight_delay_insurance.passenger_import',0)")!=1)
                throw new IllegalStateException("已有导入任务运行中");
            db.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            stage(db,sql);
            db.setAutoCommit(false);
            try { register(db,sql); } finally { db.rollback(); }
        } catch (SQLException e) {
            System.err.println("SQLState="+e.getSQLState()+" code="+e.getErrorCode());
            System.exit(1);
        }
    }
}
