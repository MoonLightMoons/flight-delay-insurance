package com.flightdelayinsurance.module.policy.rag;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;

/** 条款解释生成器；关闭、超时或输出未通过校验时由上层回退到条款原文。 */
@FunctionalInterface
public interface PolicyGenerator {
    JsonNode generate(String question, List<PolicyRagRow> rows, PolicyRagSettings cfg, PolicyQaContext context)
            throws Exception;
}
