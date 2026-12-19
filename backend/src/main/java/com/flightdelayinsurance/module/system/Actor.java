package com.flightdelayinsurance.module.system;

import static com.flightdelayinsurance.common.Inputs.forbidden;

public record Actor(String userId,String role,String passengerId,String walletId) {
    public static final String PASSENGER="PASSENGER", OPS="OPERATIONS", ADMIN="INSURER";
    public void allow(String... allowed) {
        for (String candidate:allowed) if (candidate.equals(role)) return;
        throw forbidden();
    }
    public long passenger() {
        allow(PASSENGER);
        return Long.parseLong(passengerId);
    }
    public String ref() { return "user-"+userId; }
    public boolean admin() { return ADMIN.equals(role); }
}
