package com.flightdelayinsurance.module.policy.rag;

import java.math.BigDecimal;
import java.util.regex.Pattern;

/** 只解析明确的到达延误。不推断起飞延误、范围、负数或多个假设。 */
public final class ArrivalDelay {
    private ArrivalDelay() {}
    private static final String NUMBER = "(?:[0-9]{1,5}(?:\\.[0-9]{1,3})?|[零一二两三四五六七八九十]{1,3})";
    private static final String DURATION = "(?:(" + NUMBER + ")(?:个)?小时)?(?:(" + NUMBER + ")分(?:钟)?)?";
    private static final Pattern ARRIVAL = Pattern.compile(
            "(?:航班)?(?:到达|到港|落地)(?:延误|晚点|晚)(?:了|为)?" + DURATION
            + "[，,]?(?:(?:可以|能|会|是否|能否|可否)?(?:赔付|获赔|赔偿|赔|理赔)(?:吗|么|多少|多少钱)?)?[？?。]?");
    private static final Pattern FOLLOW = Pattern.compile("(?:那|如果|那如果)?(" + DURATION + ")(?:呢|赔吗)?[？?]?");

    public static String followUp(String last, String question) {
        var match = FOLLOW.matcher(question);
        if (!last.matches(".*(?:到达|到港|落地)(?:延误|晚点).*") || !match.matches() || match.group(1).isBlank())
            return question;
        return "到达延误" + match.group(1) + "赔吗";
    }

    static int minutes(String text) {
        var m = ARRIVAL.matcher(text.replaceAll("\\s+",""));
        if (!m.matches() || m.group(1)==null && m.group(2)==null) return -1;
        try {
            var hours = number(m.group(1));
            var minutes = number(m.group(2));
            if (m.group(1)!=null && m.group(2)!=null
                    && (hours.scale()>0 || minutes.compareTo(BigDecimal.valueOf(60))>=0)) return -1;
            return hours.multiply(BigDecimal.valueOf(60)).add(minutes).intValueExact();
        } catch (ArithmeticException | NumberFormatException invalid) {
            return -1;
        }
    }

    private static BigDecimal number(String value) {
        if (value==null) return BigDecimal.ZERO;
        if (Character.isDigit(value.charAt(0))) return new BigDecimal(value);
        String digits = "零一二三四五六七八九";
        String s = value.replace('两','二');
        if (s.equals("十")) return BigDecimal.TEN;
        if (s.length()==1) return BigDecimal.valueOf(digits.indexOf(s));
        if (!s.matches("[一二三四五六七八九]?十[一二三四五六七八九]?")) throw new NumberFormatException();
        return BigDecimal.valueOf((s.startsWith("十") ? 1 : digits.indexOf(s.charAt(0))) * 10
                + (s.endsWith("十") ? 0 : digits.indexOf(s.charAt(s.length()-1))));
    }
}
