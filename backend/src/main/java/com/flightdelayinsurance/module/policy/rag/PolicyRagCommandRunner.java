package com.flightdelayinsurance.module.policy.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 命令行任务（init、status、rebuild、verify 与 benchmark），通过
 * --policy.rag.command=... 触发，非 Web 方式启动时执行完即退出。
 */
@Component
@ConditionalOnProperty(name = "policy.rag.command")
public class PolicyRagCommandRunner implements CommandLineRunner {
    private final Environment environment;
    private final String command;
    private final boolean apply;
    private final String output;
    private final String cases;

    public PolicyRagCommandRunner(Environment environment, @Value("${policy.rag.command}") String command,
            @Value("${policy.rag.apply:false}") boolean apply,
            @Value("${policy.rag.output:retrieval-results.json}") String output,
            @Value("${policy.rag.cases:}") String cases) {
        this.environment = environment;
        this.command = command;
        this.apply = apply;
        this.output = output;
        this.cases = cases;
    }

    @Override
    public void run(String... args) throws Exception {
        PolicyRagSettings cfg = PolicyRagSettings.from(environment::getProperty);
        PolicyClauseCatalog catalog = PolicyClauseCatalog.defaultCatalog();
        switch (command) {
            case "init" -> {
                requireConfigured(cfg, "初始化集合");
                System.out.println(PolicyRagUtil.json(init(cfg)));
            }
            case "status" -> System.out.println(PolicyRagUtil.json(PolicyRagCollection.status(cfg, catalog)));
            case "verify" -> {
                requireConfigured(cfg, "检索自检");
                ObjectNode report = verify(cfg, catalog);
                System.out.println(PolicyRagUtil.json(report));
                if (!report.path("ok").asBoolean()) throw new IllegalStateException("检索自检未通过，请核对集合、维度与发布结果");
            }
            case "sync", "rebuild" -> {
                requireConfigured(cfg, "条款发布");
                // 知识库只有几十个片段，全量重建比增量比对更简单可靠；sync 保留为同义命令。
                System.out.println(PolicyRagUtil.json(PolicyRagRebuild.rebuild(cfg, catalog, apply, command)));
            }
            case "benchmark" -> {
                requireConfigured(cfg, "检索评测");
                runBenchmark(cfg, catalog);
            }
            default -> throw new IllegalArgumentException(
                    "仅支持 init、status、rebuild（或同义的 sync）、verify 或 benchmark");
        }
    }

    /** 缺配置时直接列出键名，避免只抛出“未配置向量数据库”这类无法动作的错误。 */
    private static void requireConfigured(PolicyRagSettings cfg, String action) {
        if (cfg.configured()) return;
        throw new PolicyRagException(action + "需要以下配置：" + String.join("、", cfg.missing()));
    }

    private static Double round(Double value) {
        return value == null ? null : Math.round(value * 1000) / 1000.0;
    }

    private ObjectNode init(PolicyRagSettings cfg) {
        PolicyRagCollection.Info info = PolicyRagCollection.ensure(cfg);
        ObjectNode out = PolicyRagUtil.JSON.createObjectNode();
        out.put("collection", cfg.collection());
        out.put("exists", info.exists());
        out.put("vectorSize", info.size());
        out.put("distance", info.distance());
        out.put("pointsCount", info.points());
        out.put("collectionStatus", info.status());
        ArrayNode indexes = out.putArray("payloadIndexes");
        info.indexes().stream().sorted().forEach(indexes::add);
        out.put("embeddingModel", cfg.embedding() == null ? null : cfg.embedding().model());
        out.put("message", "集合已就绪，可执行 --policy.rag.command=rebuild --policy.rag.apply=true 全量发布审核条款");
        return out;
    }

    private ObjectNode verify(PolicyRagSettings cfg, PolicyClauseCatalog catalog) {
        PolicyClauseCatalog.ReviewProduct product = catalog.review().stream()
                .filter(item -> "STD".equals(item.productCode())).findFirst()
                .orElseThrow(() -> new PolicyRagException("条款清单缺少标准版"));
        PolicyRagQdrantSearch search = new PolicyRagQdrantSearch(catalog);
        PolicyRagCollection.Info info = PolicyRagCollection.inspect(cfg);

        ObjectNode report = PolicyRagUtil.JSON.createObjectNode();
        report.put("collection", cfg.collection());
        report.put("exists", info.exists());
        report.put("vectorSize", info.size());
        report.put("pointsCount", info.points());
        boolean ok = info.exists() && info.size() != null;
        if (info.exists()) {
            report.put("distance", info.distance());
            report.put("sparseVector", info.sparse());
            ArrayNode indexes = report.putArray("payloadIndexes");
            new ArrayList<>(info.indexes()).stream().sorted().forEach(indexes::add);
            boolean distanceOk = PolicyRagCollection.DISTANCE.equals(info.distance());
            boolean sparseOk = PolicyRagCollection.SPARSE_MODIFIER.equals(info.sparse());
            boolean indexesOk = info.indexes().containsAll(PolicyRagCollection.KEYWORD_FIELDS)
                    && info.indexes().containsAll(PolicyRagCollection.INTEGER_FIELDS);
            report.put("distanceOk", distanceOk);
            report.put("sparseOk", sparseOk);
            report.put("indexesComplete", indexesOk);
            ok &= distanceOk && sparseOk && indexesOk;
            if (info.size() != null) {
                int dimension = PolicyRagCollection.probeDimension(cfg);
                report.put("embeddingDimension", dimension);
                report.put("dimensionMatches", dimension == info.size());
                ok &= dimension == info.size();
            }
            // 指纹覆盖 Embedding 模型、查询与文档前缀；按条款清单逐条核对片段 ID、摘要与数量。
            PolicyRagCollection.Chunks chunks = PolicyRagCollection.chunks(cfg, catalog);
            report.put("expectedFingerprint", cfg.fingerprint());
            report.put("expectedChunks", chunks.expected());
            report.put("currentProfileChunks", chunks.current());
            report.put("staleChunks", chunks.stale());
            report.put("unexpectedChunks", chunks.unexpected());
            report.put("missingChunks", chunks.missing());
            report.put("digestMismatches", chunks.digestMismatch());
            ArrayNode missingNode = report.putArray("missingIds");
            chunks.missingIds().stream().limit(20).forEach(missingNode::add);
            report.put("chunksComplete", chunks.complete());
            ok &= chunks.complete();
        }
        ArrayNode cases = report.putArray("cases");
        // 每条用例都声明必须命中的条款 id，避免“有召回但命中了错误条款”也算通过。
        String[][] smoke = {
                {"到达延误多少分钟可以赔付", "sim", "STD-1.0-3"},
                {"取消和延误能叠加吗", "sim", "STD-1.0-4"},
                {"最晚什么时候能投保", "sim", "STD-1.0-2"},
                {"中国规定和标准版延误门槛有何不同", "mixed", "CN-03", "STD-1.0-3"}
        };
        for (String[] item : smoke) {
            ObjectNode row = cases.addObject();
            row.put("question", item[0]);
            row.put("scope", item[1]);
            List<String> expected = List.of(item).subList(2, item.length);
            ArrayNode expectedNode = row.putArray("expected");
            expected.forEach(expectedNode::add);
            long start = System.nanoTime();
            try {
                List<PolicyRagRow> hits = search.search(item[0], product, item[1], cfg, "hybrid", 3);
                row.put("ms", (System.nanoTime() - start) / 1_000_000);
                row.put("hits", hits.size());
                ArrayNode ids = row.putArray("ids");
                hits.forEach(hit -> ids.add(hit.entry().id()));
                ArrayNode kinds = row.putArray("kinds");
                hits.forEach(hit -> kinds.add(hit.entry().kind()));
                ArrayNode similarity = row.putArray("similarity");
                hits.forEach(hit -> similarity.add(round(hit.similarity())));
                ArrayNode lexical = row.putArray("lexical");
                hits.forEach(hit -> lexical.add(round(hit.lexical())));
                List<String> hitIds = hits.stream().map(hit -> hit.entry().id()).toList();
                boolean pass = !hits.isEmpty() && hitIds.containsAll(expected);
                if ("mixed".equals(item[1]))
                    pass = pass && hits.stream().anyMatch(hit -> "PUBLIC".equals(hit.entry().kind()))
                            && hits.stream().anyMatch(hit -> "SIM".equals(hit.entry().kind()));
                row.put("pass", pass);
                ok &= pass;
            } catch (RuntimeException e) {
                row.put("ms", (System.nanoTime() - start) / 1_000_000);
                row.put("pass", false);
                row.put("error", e.getMessage());
                ok = false;
            }
        }
        report.put("ok", ok);
        return report;
    }

    private void runBenchmark(PolicyRagSettings cfg, PolicyClauseCatalog catalog) throws Exception {
        Path input = resolveCases();
        List<JsonNode> questions = new ArrayList<>();
        for (JsonNode item : PolicyRagUtil.JSON.readTree(Files.readString(input))) questions.add(item);
        PolicyClauseCatalog.ReviewProduct product = catalog.review().stream()
                .filter(item -> "STD".equals(item.productCode())).findFirst()
                .orElseThrow(() -> new PolicyRagException("条款清单缺少标准版"));
        ObjectNode report = PolicyRagBenchmark.run(cfg, questions, new PolicyRagQdrantSearch(catalog), product, 3);
        String text = PolicyRagUtil.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report) + "\n";
        Files.writeString(Path.of(output), text);
        System.out.println("已写入 " + output);
    }

    private Path resolveCases() {
        if (!cases.isBlank()) return Path.of(cases);
        for (Path candidate : List.of(Path.of("scripts/policy/rag/retrieval-cases.json"),
                Path.of("../scripts/policy/rag/retrieval-cases.json"),
                Path.of("../../scripts/policy/rag/retrieval-cases.json"))) {
            if (Files.isRegularFile(candidate)) return candidate;
        }
        throw new PolicyRagException("未找到 retrieval-cases.json");
    }
}
