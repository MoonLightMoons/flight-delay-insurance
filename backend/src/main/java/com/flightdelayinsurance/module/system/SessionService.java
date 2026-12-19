package com.flightdelayinsurance.module.system;

import com.flightdelayinsurance.common.exception.BusinessException;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.security.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.US_ASCII;

@Service
@Profile("business")
public class SessionService {
    private final JdbcTemplate db;
    private final SecureRandom random=new SecureRandom();
    private final String dummy=PasswordHash.encode(UUID.randomUUID().toString());
    public SessionService(JdbcTemplate db) { this.db=db; }

    private static BusinessException unauthorized() {
        return new BusinessException(HttpStatus.UNAUTHORIZED,"请核对账号或重新登录");
    }
    private static byte[] digest(String value) {
        try { return MessageDigest.getInstance("SHA-256").digest(value.getBytes(US_ASCII)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    public Map<String,Object> login(String username,String password) {
        var rows=db.queryForList("""
            SELECT u.user_id,u.password_hash FROM app_user u LEFT JOIN passenger p USING(passenger_id)
            WHERE u.username=? AND u.enabled=1 AND (u.passenger_id IS NULL OR p.status='ACTIVE')
            """,username);
        String hash=rows.isEmpty()?dummy:(String)rows.getFirst().get("password_hash");
        if (!PasswordHash.matches(password,hash) || rows.isEmpty()) throw unauthorized();
        byte[] raw=new byte[32]; random.nextBytes(raw);
        String token=HexFormat.of().formatHex(raw);
        db.update("DELETE FROM app_session WHERE expires_at<=UTC_TIMESTAMP(3) LIMIT 100");
        db.update("INSERT INTO app_session(token_hash,user_id,expires_at) VALUES (?,?,UTC_TIMESTAMP(3)+INTERVAL 2 HOUR)",
            digest(token),rows.getFirst().get("user_id"));
        return Map.of("accessToken",token,"expiresIn",7200,"user",identify("Bearer "+token));
    }
    private static byte[] parse(String header) {
        if (header==null || !header.matches("Bearer [0-9a-f]{64}")) throw unauthorized();
        return digest(header.substring(7));
    }
    public Actor identify(String header) {
        var actors=db.query("""
            SELECT u.user_id,u.role_code,p.passenger_id,w.wallet_id
            FROM app_session s JOIN app_user u USING(user_id)
            LEFT JOIN passenger p ON p.passenger_id=u.passenger_id
            LEFT JOIN passenger_wallet w ON w.passenger_id=p.passenger_id
            WHERE s.token_hash=? AND s.expires_at>UTC_TIMESTAMP(3) AND u.enabled=1
            AND (u.passenger_id IS NULL OR p.status='ACTIVE')
            """,(rs,n)->new Actor(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4)),parse(header));
        if (actors.isEmpty()) throw unauthorized();
        return actors.getFirst();
    }
    public void logout(String header) { db.update("DELETE FROM app_session WHERE token_hash=?",parse(header)); }
}
