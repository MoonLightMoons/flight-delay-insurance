package com.flightdelayinsurance.module.policy.rag;

import com.ibm.icu.text.BreakIterator;
import com.ibm.icu.util.ULocale;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 中文分词 + 相邻汉字双字生成稀疏向量词项，词项按 SHA-256 前 32 位映射到稀疏索引。 */
public final class PolicySparse {
    public record SparseVector(List<Long> indices, List<Double> values) {
    }

    private static final Pattern HAN_BIGRAM = Pattern.compile("(?=(\\p{Script=Han}{2}))");

    private PolicySparse() {
    }

    public static SparseVector sparse(String text, boolean document) {
        String s = PolicyRagUtil.nfkc(text).toLowerCase(Locale.ROOT);
        List<String> tokens = wordTokens(s);
        Matcher matcher = HAN_BIGRAM.matcher(s);
        while (matcher.find()) tokens.add(matcher.group(1));

        Map<Long, Integer> counts = new HashMap<>();
        for (String token : tokens) {
            long id = Long.parseLong(PolicyRagUtil.sha256Hex(token).substring(0, 8), 16);
            counts.merge(id, 1, Integer::sum);
        }
        List<Long> indices = new ArrayList<>(counts.keySet());
        Collections.sort(indices);
        // 固定参考长度使追加条款无需重写旧向量。k1=1.2，b=0.75。
        double norm = 1.2 * (0.25 + 0.75 * tokens.size() / 64.0);
        List<Double> values = new ArrayList<>(indices.size());
        for (long id : indices) {
            int count = counts.get(id);
            values.add(document ? 2.2 * count / (count + norm) : 1.0);
        }
        return new SparseVector(indices, values);
    }

    /** 使用与 Node Intl.Segmenter('zh-CN', {granularity:'word'}) 相同的 ICU 78.3 词典分词。 */
    private static List<String> wordTokens(String text) {
        BreakIterator iterator = BreakIterator.getWordInstance(new ULocale("zh-CN"));
        iterator.setText(text);
        List<String> tokens = new ArrayList<>();
        for (int start = iterator.first(), end = iterator.next(); end != BreakIterator.DONE;
                start = end, end = iterator.next()) {
            String word = text.substring(start, end);
            if (word.codePoints().anyMatch(Character::isLetterOrDigit)) tokens.add(word);
        }
        return tokens;
    }
}
