package com.flightdelayinsurance.common;

import com.flightdelayinsurance.common.exception.BusinessException;
import org.springframework.http.HttpStatus;
import java.time.LocalDate;
import java.util.Locale;

public final class Inputs {
    private Inputs() {}
    public static BusinessException bad(String message) {
        return new BusinessException(HttpStatus.BAD_REQUEST,message);
    }
    public static BusinessException missing(String name) {
        return new BusinessException(HttpStatus.NOT_FOUND,name+"不存在");
    }
    public static BusinessException forbidden() {
        return new BusinessException(HttpStatus.FORBIDDEN,"没有该操作权限");
    }
    public static void require(boolean valid,String message) {
        if (!valid) throw bad(message);
    }
    public static long id(String s) {
        if (s!=null && s.matches("[1-9][0-9]{0,18}")) {
            try { return Long.parseLong(s); } catch (NumberFormatException ignored) {}
        }
        throw bad("编号应为正整数");
    }
    public static String key(String key) {
        require(key!=null && key.matches("(?i)[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}"),"请求号应为 UUID");
        return key.toLowerCase(Locale.ROOT);
    }
    public static void window(LocalDate from, LocalDate to, int maxDays) {
        require(from!=null && to!=null && from.isBefore(to)
            && to.toEpochDay()-from.toEpochDay()<=maxDays
            && from.getYear()>=1000 && to.getYear()<=9999,"日期区间应为 1 至 "+maxDays+" 天");
    }
    public static String text(String s,int max) {
        require(s!=null && !s.isBlank() && s.strip().length()<=max,"请填写 1 至 "+max+" 字的有效内容");
        return s.strip();
    }
}
