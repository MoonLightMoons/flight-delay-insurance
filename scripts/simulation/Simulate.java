import java.nio.file.*;
import java.sql.*;
import java.time.LocalDate;
import java.util.*;

/** 从项目根目录运行。默认只使用当前会话临时表。 */
class Simulate {
    static final List<String> TABLES = List.of("insurance_reserve", "insurance_product", "passenger",
        "passenger_wallet", "flight_operation_log", "insurance_policy", "insurance_claim", "claim_dispatch",
        "claim_appeal", "fund_transaction", "account_checkpoint");
    static final String MARKER = "BTS-SIM-500K-V1";
    final Connection db;
    final Statement sql;

    Simulate(Connection db) throws SQLException {
        this.db = db;
        sql = db.createStatement();
        sql.execute("SET time_zone='+00:00'");
        sql.execute("SET SESSION TRANSACTION ISOLATION LEVEL READ COMMITTED");
        sql.execute("SET SESSION innodb_lock_wait_timeout=8");
    }

    String value(String query) throws SQLException {
        try (var rows = sql.executeQuery(query)) {
            if (!rows.next()) throw new IllegalStateException("查询结果为空");
            return rows.getString(1);
        }
    }

    void require(String query, long expected) throws SQLException {
        String actual = value(query);
        if (!Long.toString(expected).equals(actual)) {
            throw new IllegalStateException(query + " 预期 " + expected + " 实际 " + actual);
        }
    }

    // 复用已部署表的列、索引和检查约束。持久化模式保留外键，仅航班标识指向真实表。
    void create(String name, boolean persist) throws SQLException {
        if (!persist) {
            sql.execute("CREATE TEMPORARY TABLE sim_" + name + " LIKE " + name);
            return;
        }
        String exists = " FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='sim_" + name + "'";
        if ("1".equals(value("SELECT COUNT(*)" + exists))) {
            require("SELECT COUNT(*)" + exists + " AND table_comment='" + MARKER + "'",1);
            return;
        }
        String ddl;
        try (var rows = sql.executeQuery("SHOW CREATE TABLE " + name)) {
            rows.next();
            ddl = rows.getString(2);
        }
        ddl = ddl.replace("CREATE TABLE `", "CREATE TABLE `sim_")
            .replace("CONSTRAINT `", "CONSTRAINT `sim_").replaceAll(" AUTO_INCREMENT=[0-9]+", "");
        for (String table : TABLES) {
            ddl = ddl.replace("REFERENCES `" + table + "`", "REFERENCES `sim_" + table + "`");
        }
        sql.execute(ddl + " COMMENT='" + MARKER + "'");
    }

    void prepare(boolean persist) throws SQLException {
        require("SELECT DATABASE()='flight_delay_insurance' AND @@read_only=0 AND @@foreign_key_checks=1",1);
        require("SELECT CONVERT_TZ('2025-07-01 12:00:00','America/New_York','+00:00')='2025-07-01 16:00:00'",1);
        if (persist) require("SELECT GET_LOCK('flight_delay_insurance.sim_v1',0)",1);
        for (String name : TABLES) create(name,persist);
        sql.execute("""
            CREATE TEMPORARY TABLE sample_flight(slot INT PRIMARY KEY,flight_id BIGINT UNIQUE,zone VARCHAR(64) NOT NULL,
                departure DATETIME NOT NULL,terminal VARCHAR(32) NOT NULL,delay_minutes INT,event_time DATETIME NOT NULL)
            """);
        sql.execute("""
            CREATE TEMPORARY TABLE sample_order(id BIGINT PRIMARY KEY,passenger_id BIGINT UNIQUE,slot INT,product_id BIGINT NOT NULL)
            """);
        db.setAutoCommit(false);
        if ("0".equals(value("SELECT COUNT(*) FROM sim_insurance_reserve"))) {
            sql.executeUpdate("INSERT INTO sim_insurance_reserve(reserve_id,balance_amount) VALUES(1,100000000)");
            sql.executeUpdate("INSERT INTO sim_account_checkpoint(reserve_id,as_of,balance_amount) VALUES(1,'2023-12-01',100000000)");
            sql.executeUpdate("""
                INSERT INTO sim_insurance_product
                SELECT * FROM insurance_product WHERE status='ACTIVE' AND terms_version='1.0' AND reserve_id=1
                  AND product_code IN ('BASIC','STD','PLUS') AND coverage_hours=48 AND cutoff_minutes<1440
                """);
        }
        require("SELECT COUNT(*) FROM sim_insurance_product",3);
        for (String code : List.of("BASIC","STD","PLUS")) {
            sql.execute("SET @" + code + "=(SELECT product_id FROM sim_insurance_product WHERE product_code='" + code + "')");
        }
        db.commit();
    }

    void batch(int number, String[] statements) throws SQLException {
        LocalDate first = LocalDate.of(2024,1,1);
        LocalDate start = first.plusDays(number*731/50);
        LocalDate end = first.plusDays((number+1)*731/50);
        sql.execute("SET @batch=" + number + ",@base=" + number*10000 + ",@start=DATE('" + start + "'),@end=DATE('" + end + "')");
        int step = 0;
        for (String statement : statements) {
            if (statement.isBlank()) continue;
            step++;
            try {
                sql.executeUpdate(statement);
            } catch (SQLException e) {
                System.err.println("批次 " + number + " SQL 步骤 " + step);
                throw e;
            }
        }
        require("SELECT COUNT(*) FROM sample_order",10000);
        require("SELECT COUNT(*) FROM sim_claim_dispatch WHERE event_id BETWEEN @batch*1000+1 AND @batch*1000+1000 AND completed=1",1000);
        require("""
            SELECT COUNT(*) FROM sample_order o JOIN sim_insurance_policy p ON p.policy_id=o.id
            JOIN sim_insurance_claim c ON c.policy_id=p.policy_id
            JOIN sim_flight_operation_log e ON e.event_id=c.event_id AND e.flight_id=p.flight_id
            JOIN sim_passenger_wallet w ON w.passenger_id=p.passenger_id
            WHERE p.passenger_id=o.passenger_id AND p.product_id=o.product_id AND e.occurred_at>=p.effective_at
            """,10000);
        require("""
            SELECT COUNT(*) FROM sample_order o STRAIGHT_JOIN sim_fund_transaction t ON t.policy_id=o.id
            JOIN sim_insurance_policy p USING(policy_id) JOIN sim_insurance_claim c USING(policy_id)
            WHERE t.wallet_id<>o.passenger_id OR t.reserve_id<>p.reserve_id OR
                IF(t.business_type='PREMIUM',t.amount<>p.premium_amount,t.amount<>c.payout_amount)
            """,0);
        require("""
            SELECT COUNT(*)-10000-(SELECT COUNT(*) FROM sim_insurance_claim
                WHERE policy_id BETWEEN @base+1 AND @base+10000 AND status='PAID')
            FROM sim_fund_transaction WHERE policy_id BETWEEN @base+1 AND @base+10000
            """,0);
        db.commit();
        System.out.printf("批次 %d 完成，共 %,d 份保单%n",number+1,(number+1)*10000);
    }

    void verify(int batches) throws SQLException {
        int travelers = Math.min(batches,5)*10000;
        require("SELECT COUNT(*) FROM sim_passenger",travelers);
        require("SELECT COUNT(*) FROM sim_passenger_wallet",travelers);
        require("SELECT COUNT(*) FROM sim_flight_operation_log",batches*1000);
        require("SELECT COUNT(*) FROM sim_account_checkpoint",travelers+1+Math.max(0,batches-45)*10000+(batches==50 ? 1 : 0));
        require("SELECT COUNT(*) FROM sim_insurance_policy",batches*10000);
        require("SELECT COUNT(*) FROM sim_insurance_claim",batches*10000);
        require("SELECT COUNT(*) FROM sim_claim_dispatch WHERE completed=1",batches*1000);
        require("""
            SELECT COUNT(*) FROM sim_passenger_wallet w LEFT JOIN (
              SELECT wallet_id,SUM(IF(business_type='PREMIUM',-amount,amount)) AS net
              FROM sim_fund_transaction GROUP BY wallet_id
            ) t USING(wallet_id) WHERE net IS NULL OR balance_amount<>5000+net
            """,0);
        require("""
            SELECT balance_amount=100000000+(SELECT SUM(IF(business_type='PREMIUM',amount,-amount))
              FROM sim_fund_transaction) FROM sim_insurance_reserve WHERE reserve_id=1
            """,1);
        if (batches==50) {
            require("""
                SELECT COUNT(DISTINCT i.flight_date) FROM sim_flight_operation_log e
                JOIN flight_identity i USING(flight_id)
                WHERE i.data_source='BTS' AND i.flight_date BETWEEN '2024-01-01' AND '2025-12-31'
                """,731);
            require("""
                SELECT COUNT(*) FROM (SELECT passenger_id FROM sim_insurance_policy
                GROUP BY passenger_id HAVING COUNT(*)=10) AS trips
                """,50000);
            require("""
                SELECT COUNT(*) FROM sim_account_checkpoint cp JOIN sim_passenger_wallet w USING(wallet_id)
                WHERE cp.as_of='2026-02-01' AND cp.balance_amount=w.balance_amount
                """,50000);
            require("""
                SELECT COUNT(*) FROM sim_account_checkpoint cp JOIN sim_insurance_reserve r USING(reserve_id)
                WHERE cp.as_of='2026-02-01' AND cp.balance_amount=r.balance_amount
                """,1);
        }
        System.out.println("保费合计 " + value("SELECT SUM(premium_amount) FROM sim_insurance_policy"));
        System.out.println("期末准备金 " + value("SELECT balance_amount FROM sim_insurance_reserve WHERE reserve_id=1"));
        for (String table : TABLES) System.out.println(table + " " + value("SELECT COUNT(*) FROM sim_" + table));
        try (var rows = sql.executeQuery("SELECT reason_code,COUNT(*),SUM(payout_amount) FROM sim_insurance_claim GROUP BY reason_code")) {
            while (rows.next()) System.out.printf("%s %s %s%n",rows.getString(1),rows.getString(2),rows.getString(3));
        }
        System.out.println("钱包和准备金逐项对账通过");
    }

    public static void main(String[] args) throws Exception {
        boolean persist = args.length==2 && args[0].equals("--import");
        int target = persist ? Integer.parseInt(args[1]) : 1;
        if ((!persist && args.length!=0) || target<1 || target>50) throw new IllegalArgumentException("用法：[--import 1..50]");
        var config = new Properties();
        if (Files.exists(Path.of(".env"))) {
            try (var input = Files.newBufferedReader(Path.of(".env"))) { config.load(input); }
        }
        for (String key : List.of("DB_URL","DB_USERNAME","DB_PASSWORD")) {
            if (System.getenv(key)!=null) config.setProperty(key,System.getenv(key));
        }
        String url = config.getProperty("DB_URL", "");
        if (!url.matches("jdbc:mysql://.+[?&]sslMode=VERIFY_IDENTITY(&.*)?")) throw new IllegalArgumentException("请检查 DB_URL 和 TLS");
        String[] statements = Files.readString(Path.of("scripts/simulation/batch.sql")).replace("\uFEFF", "").split(";");
        try (var db = DriverManager.getConnection(url,config.getProperty("DB_USERNAME"),config.getProperty("DB_PASSWORD"))) {
            var sim = new Simulate(db);
            try {
                sim.prepare(persist);
                int completed = Integer.parseInt(sim.value("SELECT COALESCE(MAX(policy_id),0) FROM sim_insurance_policy"))/10000;
                sim.require("SELECT COUNT(*) FROM sim_insurance_policy",completed*10000);
                for (int i=completed;i<target;i++) sim.batch(i,statements);
                sim.verify(Math.max(completed,target));
            } finally {
                if (!db.getAutoCommit()) db.rollback();
            }
        } catch (SQLException e) {
            System.err.printf("数据库异常 SQLState=%s code=%d%n",e.getSQLState(),e.getErrorCode());
            System.exit(1);
        }
    }
}
