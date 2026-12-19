package com.flightdelayinsurance.module.policy.rag;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 倒数排名融合：每路按 1 / (60 + 排名) 累加，排名从 1 起算，同分保持首次出现顺序。 */
public final class PolicyRagRrf {
    public record Ranked(String id, double score) {
    }

    private PolicyRagRrf() {
    }

    public static List<Ranked> rrf(List<List<Ranked>> lists) {
        Map<String, Ranked> fused = new LinkedHashMap<>();
        for (List<Ranked> list : lists) {
            for (int i = 0; i < list.size(); i++) {
                Ranked item = list.get(i);
                Ranked previous = fused.get(item.id());
                double base = previous == null ? 0 : previous.score();
                fused.put(item.id(), new Ranked(item.id(), base + 1.0 / (60 + i + 1)));
            }
        }
        List<Ranked> result = new ArrayList<>(fused.values());
        result.sort(Comparator.comparingDouble(Ranked::score).reversed());
        return result;
    }
}
