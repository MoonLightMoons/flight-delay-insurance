package com.flightdelayinsurance.module.policy.rag;

import com.fasterxml.jackson.databind.JsonNode;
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
 * 命令行任务（sync 与 benchmark），通过
 * --policy.rag.command=sync|benchmark 触发，非 Web 方式启动时执行完即退出。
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
            case "sync" -> {
                Map<String, Object> stats = PolicyRagSync.sync(cfg, apply, catalog.entries());
                System.out.println(PolicyRagUtil.json(stats));
            }
            case "benchmark" -> runBenchmark(cfg, catalog);
            default -> throw new IllegalArgumentException("仅支持 sync 或 benchmark");
        }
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
