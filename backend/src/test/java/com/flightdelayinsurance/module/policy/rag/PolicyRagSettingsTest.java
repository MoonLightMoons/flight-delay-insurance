package com.flightdelayinsurance.module.policy.rag;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 召回阈值、超时与缺失配置清单：换模型后只需改环境变量，不重新编译。 */
class PolicyRagSettingsTest {
    @Test
    void defaultsKeepThresholdsAndReportMissingKeys() {
        PolicyRagSettings cfg = PolicyRagSettings.fromMap(Map.of());
        assertEquals(0.78, cfg.minSimilarity(), 1e-9);
        assertEquals(0.90, cfg.strongSimilarity(), 1e-9);
        assertEquals(7000, cfg.embedTimeoutMs());
        assertEquals(12000, cfg.chatTimeoutMs());
        assertEquals(List.of("POLICY_QDRANT_URL", "POLICY_EMBEDDING_BASE_URL", "POLICY_EMBEDDING_MODEL"),
                cfg.missing());
    }

    @Test
    void thresholdsAreConfigurableWithoutRebuild() {
        PolicyRagSettings cfg = PolicyRagSettings.fromMap(Map.of(
                "POLICY_QDRANT_URL", "http://127.0.0.1:6333",
                "POLICY_EMBEDDING_BASE_URL", "http://127.0.0.1:18090",
                "POLICY_EMBEDDING_MODEL", "stub",
                "POLICY_RAG_MIN_SIMILARITY", "0.6",
                "POLICY_RAG_STRONG_SIMILARITY", "0.85"));
        assertTrue(cfg.configured());
        assertTrue(cfg.missing().isEmpty());
        assertEquals(0.6, cfg.minSimilarity(), 1e-9);
        assertEquals(0.85, cfg.strongSimilarity(), 1e-9);
    }

    @Test
    void rejectsOutOfRangeOrInvertedThresholds() {
        assertThrows(PolicyRagException.class,
                () -> PolicyRagSettings.fromMap(Map.of("POLICY_RAG_MIN_SIMILARITY", "1.2")));
        assertThrows(PolicyRagException.class, () -> PolicyRagSettings.fromMap(Map.of(
                "POLICY_RAG_MIN_SIMILARITY", "0.9", "POLICY_RAG_STRONG_SIMILARITY", "0.8")));
    }
}
