package com.flightdelayinsurance.module.policy.demo;

import org.junit.jupiter.api.Test;
import java.sql.SQLException;
import static com.flightdelayinsurance.module.policy.demo.PolicySharedIT.TestTables.scoped;
import static org.junit.jupiter.api.Assertions.*;

class PolicyTableScopeTest {
    @Test void onlyTestTablesAreWrittenAndFlightReferencesAreUnchanged() throws Exception {
        assertEquals("SELECT passenger_id FROM s103_test_passenger WHERE passenger_id=? FOR UPDATE",
                scoped("SELECT passenger_id FROM passenger WHERE passenger_id=? FOR UPDATE"));
        assertEquals("SELECT policy_id FROM s103_test_insurance_policy JOIN flight_identity USING(flight_id)",
                scoped("SELECT policy_id FROM insurance_policy JOIN flight_identity USING(flight_id)"));
        assertEquals("UPDATE s103_test_passenger_wallet SET balance_amount=balance_amount-? WHERE passenger_id=?",
                scoped("UPDATE passenger_wallet SET balance_amount=balance_amount-? WHERE passenger_id=?"));
        assertEquals("INSERT INTO s103_test_fund_transaction(amount) SELECT premium_amount FROM s103_test_insurance_product",
                scoped("INSERT INTO fund_transaction(amount) SELECT premium_amount FROM insurance_product"));
        for (String statement : new String[]{"UPDATE flight_schedule SET status=?", "DELETE FROM insurance_policy",
                "UPDATE passenger SET status=?", "SELECT 1; UPDATE flight_schedule SET status=?", "DROP TABLE insurance_policy"})
            assertThrows(SQLException.class,()->scoped(statement));
    }
}
