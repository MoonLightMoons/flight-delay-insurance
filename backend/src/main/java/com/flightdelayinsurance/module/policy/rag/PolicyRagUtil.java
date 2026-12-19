package com.flightdelayinsurance.module.policy.rag;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.Arrays;
import java.util.HexFormat;

/** RAG 实现共用的哈希、NFKC 归一化与 JSON 序列化工具。 */
final class PolicyRagUtil {
    static final ObjectMapper JSON = new ObjectMapper();

    private PolicyRagUtil() {
    }

    static boolean has(String value) {
        return value != null && !value.isEmpty();
    }

    static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String nfkc(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFKC);
    }

    /** 等价于 JSON.stringify 数组；null 输出为 null，其余按 Jackson 默认规则。 */
    static String jsonArray(Object... values) {
        return json(Arrays.asList(values));
    }

    static String json(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new PolicyRagException("JSON 序列化失败");
        }
    }

    /** 等价于 JavaScript String.prototype.trim。 */
    static String jsTrim(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && isJsWhitespace(value.charAt(start))) start++;
        while (end > start && isJsWhitespace(value.charAt(end - 1))) end--;
        return value.substring(start, end);
    }

    private static boolean isJsWhitespace(char ch) {
        return ch <= ' ' || Character.isWhitespace(ch) || Character.isSpaceChar(ch)
                || ch == '\uFEFF';
    }
}
