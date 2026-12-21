import java.math.BigDecimal;
import java.nio.file.*;
import java.sql.*;
import java.time.LocalDate;
import java.util.*;

/** 从仓库根目录运行。整段重算使用左闭右开 UTC 日期，未指定日期时覆盖现有流水。 */
class RefreshProductDaily {
    static final String SOURCE = """
        SELECT DATE(t.occurred_at),p.product_id,t.currency,
               SUM(t.business_type='PREMIUM'),SUM(IF(t.business_type='PREMIUM',t.amount,0)),
               SUM(t.business_type='PAYOUT'),SUM(IF(t.business_type='PAYOUT',t.amount,0))
        FROM fund_transaction t JOIN insurance_policy p ON p.policy_id=t.policy_id
        WHERE t.occurred_at>=? AND t.occurred_at<?
        GROUP BY DATE(t.occurred_at),p.product_id,t.currency ORDER BY 1,2,3
        """;
    static final String TARGET = """
        SELECT settled_on,product_id,currency,premium_count,premium_amount,payout_count,payout_amount
        FROM analytics_settlement_product_daily WHERE settled_on>=? AND settled_on<? ORDER BY 1,2,3
        """;
    record Day(LocalDate date,long product,String currency,long premiums,BigDecimal income,long payouts,BigDecimal expense) {}
    static List<Day> read(Connection db,String sql,LocalDate start,LocalDate end) throws SQLException {
        var days=new ArrayList<Day>();
        try(var s=db.prepareStatement(sql)) {
            s.setObject(1,start); s.setObject(2,end);
            try(var r=s.executeQuery()) {
                while(r.next()) days.add(new Day(r.getObject(1,LocalDate.class),r.getLong(2),r.getString(3),
                        r.getLong(4),r.getBigDecimal(5),r.getLong(6),r.getBigDecimal(7)));
            }
        }
        return days;
    }
    public static void main(String[] args) throws Exception {
        if(args.length!=0 && args.length!=2) throw new IllegalArgumentException("[YYYY-MM-DD YYYY-MM-DD]");
        Properties p=new Properties();
        if(Files.exists(Path.of(".env"))) try(var f=Files.newBufferedReader(Path.of(".env"))) { p.load(f); }
        for(String key:List.of("DB_URL","DB_USERNAME","DB_PASSWORD"))
            if(System.getenv(key)!=null) p.setProperty(key,System.getenv(key));
        String url=p.getProperty("DB_URL","");
        if(!url.matches("jdbc:mysql://.+[?&]sslMode=VERIFY_IDENTITY(&.*)?")) throw new IllegalArgumentException("TLS");
        if(!url.contains("rewriteBatchedStatements=")) url+="&rewriteBatchedStatements=true";
        try(var db=DriverManager.getConnection(url,p.getProperty("DB_USERNAME"),p.getProperty("DB_PASSWORD"));
            var s=db.createStatement()) {
            if(!"flight_delay_insurance".equals(db.getCatalog()) || db.isReadOnly()) throw new IllegalStateException("目标库错误");
            s.execute("SET SESSION time_zone='+00:00', innodb_lock_wait_timeout=5");
            LocalDate start,end;
            try(var r=s.executeQuery("SELECT DATE(MIN(occurred_at)),DATE(MAX(occurred_at)),@@read_only FROM fund_transaction")) {
                if(!r.next() || r.getBoolean(3)) throw new IllegalStateException("需要主库");
                start=args.length==0 ? r.getObject(1,LocalDate.class) : LocalDate.parse(args[0]);
                if(start==null) { System.out.println("暂无流水"); return; }
                end=args.length==0 ? r.getObject(2,LocalDate.class).plusDays(1) : LocalDate.parse(args[1]);
            }
            if(!start.isBefore(end)) throw new IllegalArgumentException("日期区间无效");
            db.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            db.setAutoCommit(false);
            try {
                // 先锁定目标主键范围（含间隙），再建立流水快照。并发追加等待后由触发器补增。
                try(var del=db.prepareStatement("DELETE FROM analytics_settlement_product_daily WHERE settled_on>=? AND settled_on<?")) {
                    del.setObject(1,start); del.setObject(2,end); del.executeUpdate();
                }
                List<Day> days=read(db,SOURCE,start,end);
                try(var add=db.prepareStatement("INSERT INTO analytics_settlement_product_daily VALUES (?,?,?,?,?,?,?)")) {
                    for(var d:days) {
                        add.setObject(1,d.date()); add.setLong(2,d.product()); add.setString(3,d.currency());
                        add.setLong(4,d.premiums()); add.setBigDecimal(5,d.income());
                        add.setLong(6,d.payouts()); add.setBigDecimal(7,d.expense()); add.addBatch();
                    }
                    if(!days.isEmpty()) add.executeBatch();
                }
                if(!days.equals(read(db,TARGET,start,end))) throw new IllegalStateException("逐日对账不一致");
                db.commit();
                System.out.printf("%s .. %s rows=%d premium=%d payout=%d%n",start,end,days.size(),
                        days.stream().mapToLong(Day::premiums).sum(),days.stream().mapToLong(Day::payouts).sum());
            } catch(Exception e) {db.rollback(); throw e;}
        }
    }
}
