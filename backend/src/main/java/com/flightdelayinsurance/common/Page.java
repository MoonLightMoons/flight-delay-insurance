package com.flightdelayinsurance.common;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

public record Page(Integer page,Integer pageSize) {
    public Page {
        page=page==null?1:page;
        pageSize=pageSize==null?20:pageSize;
        Inputs.require(page>0 && pageSize>0 && pageSize<=100,"页码从 1 开始，每页 1 至 100 条");
    }
    public long offset() { return ((long)page-1)*pageSize; }
    public Map<String,Object> result(Object items,long total) {
        return Map.of("items",items,"page",page,"pageSize",pageSize,"total",total);
    }
    /** 投影、表名和排序仅来自服务端常量，筛选值全部绑定。 */
    public Map<String,Object> query(JdbcTemplate db,String columns,String from,String order,Object... params) {
        long total=db.queryForObject("SELECT COUNT(*) "+from,Long.class,params);
        var args=new ArrayList<>(Arrays.asList(params));
        args.add(pageSize); args.add(offset());
        var items=db.queryForList("SELECT "+columns+" "+from+" ORDER BY "+order+" LIMIT ? OFFSET ?",args.toArray());
        return result(items,total);
    }
}
