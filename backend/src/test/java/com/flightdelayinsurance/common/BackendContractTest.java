package com.flightdelayinsurance.common;

import static org.junit.jupiter.api.Assertions.*;
import com.flightdelayinsurance.common.exception.BusinessException;
import com.flightdelayinsurance.module.flight.FlightRules;
import com.flightdelayinsurance.module.system.PasswordHash;
import org.junit.jupiter.api.Test;

class BackendContractTest {
    @Test void passwordsUseIndividualSaltsAndVerification() {
        String input="test-only-principal-7789";
        var a=PasswordHash.encode(input);
        assertNotEquals(a,PasswordHash.encode(input));
        assertTrue(PasswordHash.matches(input,a));
        assertFalse(PasswordHash.matches(input+"x",a));
        assertFalse(PasswordHash.matches(input,"malformed"));
    }
    @Test void validateBusinessIdentifiersAndPagination() {
        assertEquals(Long.MAX_VALUE,Inputs.id(Long.toString(Long.MAX_VALUE)));
        for(String s:new String[]{"-1","01","0","1e1","9223372036854775808","1 OR 1"})
            assertThrows(BusinessException.class,()->Inputs.id(s));
        assertThrows(BusinessException.class,()->new Page(0,1));
        assertThrows(BusinessException.class,()->new Page(1,101));
        assertEquals(40,new Page(3,20).offset());
    }
    @Test void terminalCorrectionIsExplicit() {
        FlightRules.transition("SCHEDULED","DEPARTED",null);
        FlightRules.transition("DEPARTED","ARRIVED",null);
        FlightRules.transition("ARRIVED","ARRIVED","航司更正 E9");
        assertThrows(BusinessException.class,()->FlightRules.transition("ARRIVED","ARRIVED",null));
        assertThrows(BusinessException.class,()->FlightRules.transition("ARRIVED","SCHEDULED","更正"));
        assertThrows(BusinessException.class,()->FlightRules.transition("SCHEDULED","ARRIVED",null));
        assertEquals("UNKNOWN",FlightRules.delayLabel("DIVERTED",120));
        assertEquals("ON_TIME",FlightRules.delayLabel("ARRIVED",14));
        assertEquals("DELAYED",FlightRules.delayLabel("ARRIVED",15));
    }
}
