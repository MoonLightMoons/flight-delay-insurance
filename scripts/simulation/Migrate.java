import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.stream.Collectors;

/** 将完整的 BTS-SIM-500K-V1 批次迁入正式业务表。 */
class Migrate {
    static final long OFFSET = 10_000_000;
    static final String RANGE = " BETWEEN 10000001 AND 11000000";
    static final Map<String,Integer> EXPECTED = Map.ofEntries(
        Map.entry("insurance_product",3), Map.entry("insurance_reserve",1),
        Map.entry("passenger",50000), Map.entry("passenger_wallet",50000),
        Map.entry("flight_operation_log",50000), Map.entry("insurance_policy",500000),
        Map.entry("insurance_claim",500000), Map.entry("claim_dispatch",50000),
        Map.entry("claim_appeal",4365), Map.entry("fund_transaction",527735),
        Map.entry("account_checkpoint",100002));
    final Simulate sim;
    final Statement sql;
    final Map<String,List<String>> columns = new LinkedHashMap<>();

    Migrate(Connection db) throws SQLException {
        sim = new Simulate(db);
        sql = sim.sql;
        sim.require("SELECT DATABASE()='flight_delay_insurance' AND @@read_only=0 AND @@foreign_key_checks=1",1);
        sim.require("SELECT GET_LOCK('flight_delay_insurance.sim_v1',0)",1);
        for (String table : Simulate.TABLES) {
            sim.require("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                + "AND table_name='sim_" + table + "' AND table_comment='" + Simulate.MARKER + "'",1);
            var names = new ArrayList<String>();
            try (var rows = sql.executeQuery("SELECT column_name FROM information_schema.columns "
                    + "WHERE table_schema=DATABASE() AND table_name='sim_" + table
                    + "' AND generation_expression='' ORDER BY ordinal_position")) {
                while (rows.next()) names.add(rows.getString(1));
            }
            columns.put(table,names);
        }
    }

    String expression(String table, String column) {
        if (table.equals("insurance_product")) return "s." + column;
        return switch (column) {
            case "terms_snapshot" -> "JSON_SET(s.terms_snapshot,'$.reserveId',CAST(s.reserve_id+10000000 AS CHAR))";
            case "passenger_id","wallet_id","reserve_id","policy_id","after_policy_id","event_id",
                 "claim_id","transaction_id","appeal_id","checkpoint_id" -> "s." + column + "+" + OFFSET;
            default -> "s." + column;
        };
    }

    void copy(String table, String where) throws SQLException {
        var names = columns.get(table);
        String fields = names.stream().map(name -> {
            if (name.equals("balance_amount") && table.equals("insurance_reserve")) return "100000000";
            if (name.equals("balance_amount") && table.equals("passenger_wallet")) return "5000";
            return expression(table,name);
        }).collect(Collectors.joining(","));
        sql.executeUpdate("INSERT INTO " + table + " (" + String.join(",",names) + ") SELECT "
            + fields + " FROM sim_" + table + " s WHERE " + where + " ORDER BY s." + names.getFirst());
    }

    void compare(String table) throws SQLException {
        var names = columns.get(table);
        String id = names.getFirst();
        int count = EXPECTED.get(table);
        sim.require("SELECT COUNT(*) FROM sim_" + table,count);
        if (!table.equals("insurance_product")) {
            sim.require("SELECT COUNT(*) FROM " + table + " WHERE " + id + RANGE,count);
        }
        String match = names.stream().skip(1).map(name -> "(t." + name + " <=> "
            + expression(table,name) + ")").collect(Collectors.joining(" AND "));
        sim.require("SELECT COUNT(*) FROM sim_" + table + " s JOIN " + table + " t ON t." + id
            + "=" + expression(table,id) + " WHERE " + match,count);
        System.out.println(table + " verified " + count);
    }

    void migrate() throws SQLException {
        compare("insurance_product");
        sim.require("SELECT COUNT(*) FROM sim_insurance_policy WHERE status='EXPIRED'",500000);
        sim.require("SELECT COUNT(*) FROM sim_insurance_claim WHERE status IN ('PAID','REJECTED')",500000);
        sim.require("SELECT COUNT(*) FROM sim_claim_dispatch WHERE completed=1",50000);
        sim.require("SELECT COUNT(*) FROM sim_claim_appeal WHERE status='REJECTED'",4365);
        int done = Integer.parseInt(sim.value("SELECT COALESCE(MAX(policy_id)-10000000,0) FROM insurance_policy WHERE policy_id" + RANGE));
        if (done%10000!=0 || done>500000) throw new IllegalStateException("unexpected batch boundary");
        sim.require("SELECT COUNT(*) FROM insurance_policy WHERE policy_id" + RANGE
            + " AND terms_snapshot->>'$.source'='BTS-SIM-500K-V1'",done);
        if (done==0) {
            for (var entry : columns.entrySet()) {
                sim.require("SELECT COUNT(*) FROM " + entry.getKey() + " WHERE " + entry.getValue().getFirst() + RANGE,0);
            }
        }
        sim.db.setAutoCommit(false);
        for (int base=done;base<500000;base+=10000) {
            if (base==0) copy("insurance_reserve","1=1");
            String policies = " BETWEEN " + (base+1) + " AND " + (base+10000);
            String events = " BETWEEN " + (base/10+1) + " AND " + (base/10+1000);
            if (base<50000) {
                copy("passenger","passenger_id" + policies);
                copy("passenger_wallet","wallet_id" + policies);
            }
            copy("flight_operation_log","event_id" + events);
            copy("insurance_policy","policy_id" + policies);
            copy("insurance_claim","claim_id" + policies);
            copy("claim_dispatch","event_id" + events);
            copy("claim_appeal","claim_id" + policies);
            copy("fund_transaction","policy_id" + policies);
            String target = " BETWEEN " + (OFFSET+base+1) + " AND " + (OFFSET+base+10000);
            String delta = "SELECT wallet_id,SUM(IF(business_type='PREMIUM',amount,-amount)) net "
                + "FROM fund_transaction WHERE policy_id" + target + " GROUP BY wallet_id";
            sql.executeUpdate("UPDATE passenger_wallet w JOIN (" + delta + ") d USING(wallet_id) "
                + "SET w.balance_amount=w.balance_amount-d.net WHERE w.wallet_id" + RANGE);
            sql.executeUpdate("UPDATE insurance_reserve SET balance_amount=balance_amount+"
                + "(SELECT SUM(net) FROM (" + delta + ") d) WHERE reserve_id=10000001");
            sim.require("SELECT COUNT(*) FROM insurance_policy p JOIN insurance_claim c USING(policy_id) "
                + "JOIN fund_transaction f USING(policy_id) WHERE p.policy_id" + target
                + " AND f.business_type='PREMIUM' AND f.amount=p.premium_amount",10000);
            if (base==490000) copy("account_checkpoint","1=1");
            sim.db.commit();
            System.out.println("committed " + (base+10000));
        }
        sim.db.setAutoCommit(true);
    }

    void verify() throws SQLException {
        for (String table : Simulate.TABLES) compare(table);
        sim.require("""
            SELECT COUNT(*) FROM passenger_wallet w JOIN (
                SELECT wallet_id,SUM(IF(business_type='PREMIUM',-amount,amount)) net
                FROM fund_transaction WHERE reserve_id=10000001 GROUP BY wallet_id
            ) f USING(wallet_id) WHERE w.balance_amount=5000+net AND wallet_id BETWEEN 10000001 AND 10050000
            """,50000);
        sim.require("""
            SELECT balance_amount=100000000+(SELECT SUM(IF(business_type='PREMIUM',amount,-amount))
                FROM fund_transaction WHERE reserve_id=10000001)
            FROM insurance_reserve WHERE reserve_id=10000001
            """,1);
        sim.require("""
            SELECT COUNT(DISTINCT i.flight_date) FROM flight_operation_log l JOIN flight_identity i USING(flight_id)
            WHERE l.event_id BETWEEN 10000001 AND 10050000 AND i.data_source='BTS'
            AND i.flight_date BETWEEN '2024-01-01' AND '2025-12-31'
            """,731);
        System.out.println("ledger and dates verified");
    }

    public static void main(String[] args) throws Exception {
        if (args.length!=1 || !Set.of("migrate","verify","cleanup").contains(args[0]))
            throw new IllegalArgumentException("migrate | verify | cleanup");
        var config = new Properties();
        if (Files.exists(Path.of(".env"))) {
            try (var input=Files.newBufferedReader(Path.of(".env"))) { config.load(input); }
        }
        for (String key : List.of("DB_URL","DB_USERNAME","DB_PASSWORD")) {
            if (System.getenv(key)!=null) config.setProperty(key,System.getenv(key));
        }
        String url=config.getProperty("DB_URL","");
        if (!url.matches("jdbc:mysql://.+[?&]sslMode=VERIFY_IDENTITY(&.*)?")) throw new IllegalArgumentException("TLS");
        try (var db=DriverManager.getConnection(url,config.getProperty("DB_USERNAME"),config.getProperty("DB_PASSWORD"))) {
            try {
                var migration=new Migrate(db);
                if (args[0].equals("migrate")) migration.migrate();
                migration.verify();
                if (args[0].equals("cleanup")) {
                    String names=Simulate.TABLES.reversed().stream().map(t -> "sim_"+t).collect(Collectors.joining(","));
                    migration.sql.execute("DROP TABLE " + names);
                    System.out.println("staging tables removed");
                }
            } finally {
                if (!db.getAutoCommit()) db.rollback();
            }
        } catch (SQLException e) {
            System.err.println(e.getSQLState()+" "+e.getErrorCode()+" "+e.getStackTrace()[0]);
            for (var frame : e.getStackTrace()) if (frame.getClassName().equals("Migrate")) System.err.println(frame);
            System.exit(1);
        }
    }
}
