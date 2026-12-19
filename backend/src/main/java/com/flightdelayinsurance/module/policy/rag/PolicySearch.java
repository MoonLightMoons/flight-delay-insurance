package com.flightdelayinsurance.module.policy.rag;

import java.util.List;

/** 条款检索策略：按产品、版本、来源范围与检索方式返回候选条款。 */
@FunctionalInterface
public interface PolicySearch {
    List<PolicyRagRow> search(String text, PolicyClauseCatalog.ReviewProduct product, String scope,
            PolicyRagSettings cfg, String strategy, int limit);
}
