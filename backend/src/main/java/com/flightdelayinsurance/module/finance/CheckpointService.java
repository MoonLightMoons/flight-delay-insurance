package com.flightdelayinsurance.module.finance;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.List;
import static com.flightdelayinsurance.common.Inputs.*;

@Service
@Profile("business")
public class CheckpointService {
    private final JdbcTemplate db;
    public CheckpointService(JdbcTemplate db) { this.db=db; }

    public record Target(String walletId,String reserveId) {
        long key() {
            require((walletId==null)!=(reserveId==null),"钱包和准备金请选择一个");
            return id(walletId==null?reserveId:walletId);
        }
        String column() { return walletId==null?"reserve_id":"wallet_id"; }
        String table() { return walletId==null?"insurance_reserve":"passenger_wallet"; }
    }

    // 没有开户快照，或上次快照之后有资金变动。只返回候选编号，不锁全表。
    List<Long> pendingWallets() {
        return db.queryForList("""
            SELECT w.wallet_id FROM passenger_wallet w
            LEFT JOIN account_checkpoint c ON c.checkpoint_id=(
              SELECT checkpoint_id FROM account_checkpoint WHERE wallet_id=w.wallet_id ORDER BY as_of DESC LIMIT 1)
            WHERE c.checkpoint_id IS NULL OR EXISTS (
              SELECT 1 FROM fund_transaction f WHERE f.wallet_id=w.wallet_id AND f.occurred_at>=c.as_of)
            """,Long.class);
    }

    List<Long> reserves() {
        return db.queryForList("SELECT reserve_id FROM insurance_reserve",Long.class);
    }

    @Transactional(isolation=Isolation.READ_COMMITTED,timeout=8)
    public Instant capture(Target target,boolean automatic) {
        long key=target.key();
        String column=target.column();
        // 与结算共用账户行锁。锁成功后再读库时钟，防止等待期间已经入账。
        var rows=db.queryForList("SELECT balance_amount FROM "+target.table()+" WHERE "+column+"=? FOR UPDATE",
                BigDecimal.class,key);
        if (rows.isEmpty()) throw missing("账户");
        LocalDateTime last=db.queryForObject("SELECT MAX(as_of) FROM account_checkpoint WHERE "+column+"=?",
                LocalDateTime.class,key);
        LocalDateTime now=db.queryForObject("SELECT UTC_TIMESTAMP(3)",LocalDateTime.class);
        if (last!=null) {
            require(!last.isAfter(now),"已有未来快照，请核查数据库时间");

            if (automatic && (target.walletId()!=null || last.toLocalDate().equals(now.toLocalDate()))) {
                boolean changed=Boolean.TRUE.equals(db.queryForObject(
                    "SELECT EXISTS(SELECT 1 FROM fund_transaction WHERE "+column+"=? AND occurred_at>=?)",
                    Boolean.class,key,last));
                if (!changed) return last.toInstant(ZoneOffset.UTC);
            }
        }
        // 确保已入账流水严格早于快照。后续交易最早可以落在快照同一毫秒。
        LocalDateTime latest=db.queryForObject("SELECT MAX(occurred_at) FROM fund_transaction WHERE "+column+"=?",
                LocalDateTime.class,key);
        if (latest!=null && !latest.isBefore(now)) {
            now=db.queryForObject("SELECT UTC_TIMESTAMP(3)",LocalDateTime.class);
            require(latest.isBefore(now),"账户刚发生交易或存在未来流水，请稍后重试");
        }
        if (now.equals(last)) return last.toInstant(ZoneOffset.UTC);
        db.update("INSERT INTO account_checkpoint("+column+",as_of,balance_amount) VALUES(?,?,?)",
                key,now,rows.getFirst());
        return now.toInstant(ZoneOffset.UTC);
    }
}
