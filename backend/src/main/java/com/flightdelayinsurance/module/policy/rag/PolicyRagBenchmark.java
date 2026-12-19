package com.flightdelayinsurance.module.policy.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 检索方法对比实验：bm25、dense、hybrid 三种方式按轮换顺序执行并汇总指标。 */
public final class PolicyRagBenchmark {
    private PolicyRagBenchmark() {
    }

    private record Row(String question, String scope, List<String> relevant,
            Map<String, List<ObjectNode>> results) {
    }

    public static ObjectNode run(PolicyRagSettings cfg, List<JsonNode> questions, PolicySearch search,
            PolicyClauseCatalog.ReviewProduct product, int rounds) {
        if (cfg.rerank() != null && PolicyRagUtil.has(cfg.rerank().base()))
            throw new PolicyRagException("基础对照组需关闭可选重排服务");
        List<String> methods = List.of("bm25", "dense", "hybrid");
        List<Row> rows = new ArrayList<>();
        for (JsonNode item : questions) {
            List<String> relevant = new ArrayList<>();
            item.path("relevant").forEach(node -> relevant.add(node.asText()));
            Map<String, List<ObjectNode>> results = new LinkedHashMap<>();
            for (String method : methods) results.put(method, new ArrayList<>());
            rows.add(new Row(item.path("question").asText(), item.path("scope").asText(), relevant, results));
        }
        for (String method : methods)
            if (search.search("到达延误", product, "sim", cfg, method, 3).isEmpty())
                throw new PolicyRagException("未找到已发布的标准版条款");

        for (int round = 0; round < rounds; round++) {
            for (int i = 0; i < rows.size(); i++) {
                Row row = rows.get(i);
                for (int k = 0; k < methods.size(); k++) {
                    String method = methods.get((i + k + round) % methods.size());
                    long start = System.nanoTime();
                    List<PolicyRagRow> hits = search.search(row.question(), product, row.scope(), cfg, method, 3);
                    double elapsed = round2((System.nanoTime() - start) / 1_000_000.0);
                    List<String> top = new ArrayList<>();
                    for (PolicyRagRow hit : hits) top.add(hit.id());
                    int first = -1;
                    int matched = 0;
                    for (int index = 0; index < top.size(); index++) {
                        if (row.relevant().contains(top.get(index))) {
                            if (first < 0) first = index;
                            matched++;
                        }
                    }
                    ObjectNode run = PolicyRagUtil.JSON.createObjectNode();
                    ArrayNode topNode = run.putArray("top");
                    top.forEach(topNode::add);
                    run.put("ms", elapsed);
                    run.put("first", first + 1);
                    run.put("hits", matched);
                    row.results().get(method).add(run);
                }
            }
        }

        ObjectNode summary = PolicyRagUtil.JSON.createObjectNode();
        for (String method : methods) {
            List<ObjectNode> runs = new ArrayList<>();
            for (Row row : rows)
                for (ObjectNode run : row.results().get(method)) {
                    ObjectNode copy = run.deepCopy();
                    copy.put("count", row.relevant().size());
                    runs.add(copy);
                }
            double top1 = pct(mean(runs.stream().map(r -> r.path("first").asInt() == 1 ? 1.0 : 0.0).toList()));
            double recall = pct(mean(runs.stream()
                    .map(r -> r.path("hits").asDouble() / r.path("count").asInt()).toList()));
            double complete = pct(mean(runs.stream()
                    .map(r -> r.path("hits").asInt() == r.path("count").asInt() ? 1.0 : 0.0).toList()));
            double mrr = round2(mean(runs.stream()
                    .map(r -> r.path("first").asInt() != 0 ? 1.0 / r.path("first").asInt() : 0.0).toList()));
            List<Double> times = runs.stream().map(r -> r.path("ms").asDouble()).sorted(Comparator.naturalOrder())
                    .toList();
            ObjectNode metrics = summary.putObject(method);
            metrics.put("top1Pct", top1);
            metrics.put("recall3Pct", recall);
            metrics.put("complete3Pct", complete);
            metrics.put("mrr3", mrr);
            metrics.put("p50ms", times.get((int) Math.ceil(times.size() * 0.5) - 1));
            metrics.put("p95ms", times.get((int) Math.ceil(times.size() * 0.95) - 1));
        }

        ObjectNode report = PolicyRagUtil.JSON.createObjectNode();
        report.put("model", cfg.embedding() == null ? null : cfg.embedding().model());
        report.put("questions", rows.size());
        report.put("rounds", rounds);
        report.set("summary", summary);
        ArrayNode records = report.putArray("records");
        for (Row row : rows) {
            ObjectNode record = records.addObject();
            record.put("question", row.question());
            record.put("scope", row.scope());
            ArrayNode relevant = record.putArray("relevant");
            row.relevant().forEach(relevant::add);
            ObjectNode results = record.putObject("results");
            for (String method : methods) {
                ArrayNode list = results.putArray(method);
                row.results().get(method).forEach(list::add);
            }
        }
        return report;
    }

    private static double mean(List<Double> values) {
        double sum = 0;
        for (double value : values) sum += value;
        return values.isEmpty() ? 0 : sum / values.size();
    }

    private static double pct(double value) {
        return Math.round(value * 10000.0) / 100.0;
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }
}
