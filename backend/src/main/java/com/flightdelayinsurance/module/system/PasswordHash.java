package com.flightdelayinsurance.module.system;

import java.security.*;
import java.util.HexFormat;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

public final class PasswordHash {
    private PasswordHash() {}
    private static final HexFormat HEX=HexFormat.of();
    private static byte[] derive(String password,byte[] salt) {
        var spec=new PBEKeySpec(password.toCharArray(),salt,600000,256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        } finally { spec.clearPassword(); }
    }
    public static String encode(String password) {
        byte[] salt=new byte[16];
        new SecureRandom().nextBytes(salt);
        return HEX.formatHex(salt)+"$"+HEX.formatHex(derive(password,salt));
    }
    public static boolean matches(String password,String encoded) {
        if (encoded==null || !encoded.matches("[0-9a-f]{32}[$][0-9a-f]{64}")) return false;
        return MessageDigest.isEqual(derive(password,HEX.parseHex(encoded.substring(0,32))),
                HEX.parseHex(encoded.substring(33)));
    }
}
