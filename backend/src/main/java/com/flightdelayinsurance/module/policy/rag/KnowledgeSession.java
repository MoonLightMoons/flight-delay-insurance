package com.flightdelayinsurance.module.policy.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.flightdelayinsurance.module.ai.ToolRegistry;
import java.util.*;
import static com.flightdelayinsurance.common.Inputs.bad;

/** 本轮的可引用材料来自已审核目录，版本和正文均须一致。 */
public final class KnowledgeSession {
    private final PolicyClauseCatalog catalog;
    private final PolicyRagSettings settings;
    private final PolicySearch search;
    private final Map<String,PolicyRagRow> evidence = new LinkedHashMap<>();

    KnowledgeSession(PolicyClauseCatalog catalog, PolicyRagSettings settings, PolicySearch search) {
        this.catalog=catalog;
        this.settings=settings;
        this.search=search;
    }

    public void register(ToolRegistry tools, String bound) {
        tools.add("search_knowledge","检索审核条款和公开材料。引用返回的 id。审核产品 "
                +catalog.review().stream().map(p->p.productCode()+" "+p.productName()+" v"+p.termsVersion()).toList(),
                Map.of("query","具体检索主题，不含个人标识","product","产品代号，ALL 表示比较所有产品",
                        "scope","sim 保险条款，public 公共材料，mixed 两者"),
                List.of("query"),args -> {
                    String scope=args.path("scope").asText("sim");
                    String code=args.path("product").asText(bound);
                    if (!Set.of("sim","public","mixed").contains(scope)) throw bad("未知资料范围");
                    var hits=new LinkedHashMap<String,PolicyRagRow>();
                    for (var p:catalog.review()) {
                        if (!"ALL".equals(code) && !p.productCode().equals(code)) continue;
                        var allowed=catalog.eligible(p,scope);
                        List<PolicyRagRow> rows;
                        try {
                            rows=search.search(args.path("query").asText(),p,scope,settings,"hybrid",5);
                        } catch (PolicyRagException e) {
                            throw new com.flightdelayinsurance.common.exception.BusinessException(
                                    org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"条款检索暂不可用");
                        }
                        for (var row:rows)
                            if (allowed.contains(row.entry())) hits.putIfAbsent(row.id(),row);
                        if ("public".equals(scope)) break;
                    }
                    evidence.putAll(hits);
                    return PolicyAnswerService.citations(List.copyOf(hits.values()));
                });
    }

    List<PolicyRagRow> selected(JsonNode ids) {
        if (!ids.isArray()) return List.of();
        var selected=new LinkedHashSet<PolicyRagRow>();
        for (JsonNode id:ids) {
            var row=evidence.get(id.asText());
            if (row==null || !selected.add(row)) return List.of();
        }
        return List.copyOf(selected);
    }

    public ArrayNode citations(JsonNode ids) { return PolicyAnswerService.citations(selected(ids)); }
}
