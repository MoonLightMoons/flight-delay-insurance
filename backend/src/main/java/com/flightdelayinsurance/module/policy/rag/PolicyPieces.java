package com.flightdelayinsurance.module.policy.rag;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 按条号切分审核条款，单片上限 320 个 UTF-16 单元，并派生稳定的片段标识与摘要。 */
public final class PolicyPieces {
    public record Piece(String id, String digest, PolicyClauseCatalog.ClauseEntry entry, int part, String text) {
    }

    private static final Set<Character> SENTENCE_END = Set.of('。', '！', '？', '；', '\n');
    private static final int MAX_LENGTH = 320;

    private PolicyPieces() {
    }

    public static List<Piece> pieces(List<PolicyClauseCatalog.ClauseEntry> entries, String profile) {
        List<Piece> chunks = new ArrayList<>();
        for (PolicyClauseCatalog.ClauseEntry entry : entries) {
            if (blank(entry.id()) || blank(entry.version()) || entry.body() == null || entry.body().trim().isEmpty()
                    || blank(entry.url()) || !Set.of("SIM", "PUBLIC").contains(entry.kind())
                    || ("SIM".equals(entry.kind()) && blank(entry.productCode())))
                throw new PolicyRagException("条款缺少来源、版本或产品标识");
            List<String> parts = new ArrayList<>();
            StringBuilder text = new StringBuilder();
            for (String sentence : sentences(entry.body())) {
                if (text.length() > 0 && text.length() + sentence.length() > MAX_LENGTH) {
                    parts.add(text.toString());
                    text.setLength(0);
                }
                for (int i = 0; i < sentence.length(); ) {
                    int cp = sentence.codePointAt(i);
                    int width = Character.charCount(cp);
                    if (text.length() + width > MAX_LENGTH) {
                        parts.add(text.toString());
                        text.setLength(0);
                    }
                    text.appendCodePoint(cp);
                    i += width;
                }
            }
            if (text.length() > 0) parts.add(text.toString());
            for (int part = 0; part < parts.size(); part++) {
                String partText = parts.get(part);
                String digest = PolicyRagUtil.sha256Hex(PolicyRagUtil.jsonArray(entry.id(), entry.version(),
                        entry.productCode(), entry.kind(), entry.title(), entry.article(), entry.url(),
                        entry.tags(), part, partText, profile));
                String id = digest.substring(0, 8) + "-" + digest.substring(8, 12) + "-5" + digest.substring(13, 16)
                        + "-8" + digest.substring(17, 20) + "-" + digest.substring(20, 32);
                chunks.add(new Piece(id, digest, entry, part, partText));
            }
        }
        if (new HashSet<>(chunks.stream().map(Piece::id).toList()).size() != chunks.size())
            throw new PolicyRagException("条款片段重复");
        return chunks;
    }

    /** 与原实现 split(/(?<=[。！？；\n])/u) 一致：保留分隔符，不产生空尾段。 */
    private static List<String> sentences(String body) {
        List<String> out = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < body.length(); i++) {
            char ch = body.charAt(i);
            current.append(ch);
            if (SENTENCE_END.contains(ch)) {
                out.add(current.toString());
                current.setLength(0);
            }
        }
        if (current.length() > 0) out.add(current.toString());
        return out;
    }

    private static boolean blank(String value) {
        return value == null || value.isEmpty();
    }
}
