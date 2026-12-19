package com.flightdelayinsurance.common;

import java.sql.*;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import static com.flightdelayinsurance.common.Inputs.missing;
import static com.flightdelayinsurance.module.policy.service.PolicyRule.conflict;

public final class Sql {
    private Sql() {}
    public static long insert(JdbcTemplate db,String sql,Object... params) {
        var keys=new GeneratedKeyHolder();
        int rows=db.update(c->{
            var ps=c.prepareStatement(sql,Statement.RETURN_GENERATED_KEYS);
            for (int i=0;i<params.length;i++) ps.setObject(i+1,params[i]);
            return ps;
        },keys);
        if (rows!=1 || keys.getKey()==null) throw conflict("业务记录创建失败");
        return keys.getKey().longValue();
    }
    public static Map<String,Object> one(JdbcTemplate db,String name,String sql,Object... args) {
        var rows=db.queryForList(sql,args);
        if (rows.isEmpty()) throw missing(name);
        if (rows.size()!=1) throw conflict("记录不唯一");
        return rows.getFirst();
    }
    public static long number(Map<String,Object> row,String key) {
        return ((Number)row.get(key)).longValue();
    }
}
