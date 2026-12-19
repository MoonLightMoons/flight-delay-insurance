package com.flightdelayinsurance.module.flight;

import java.util.Set;
import static com.flightdelayinsurance.module.policy.service.PolicyRule.conflict;

public final class FlightRules {
    public static final Set<String> TERMINAL=Set.of("CANCELLED","DIVERTED","ARRIVED");
    private FlightRules() {}
    public static void transition(String old,String next,String correction) {
        boolean allowed=switch(old) {
            case "SCHEDULED" -> "DEPARTED".equals(next) || "CANCELLED".equals(next);
            case "DEPARTED" -> "ARRIVED".equals(next) || "DIVERTED".equals(next);
            default -> TERMINAL.contains(old) && TERMINAL.contains(next)
                    && correction!=null && !correction.isBlank();
        };
        if (!allowed) throw conflict("航班状态流转不合法，终态更正须提供依据");
    }
    public static String delayLabel(String status,Integer delay) {
        if (!"ARRIVED".equals(status) || delay==null) return "UNKNOWN";
        return delay>=15?"DELAYED":"ON_TIME";
    }
}
