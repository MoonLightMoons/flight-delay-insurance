package com.flightdelayinsurance.module.policy.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Qdrant 集合结构回归：命名向量、稀疏向量、payload 索引与元数据解析。 */
class PolicyRagCollectionTest {
    @Test
    void createBodyDefinesNamedAndSparseVectors() {
        ObjectNode body = PolicyRagCollection.createBody(1024);
        assertEquals(1024, body.path("vectors").path("semantic").path("size").asInt());
        assertEquals("Cosine", body.path("vectors").path("semantic").path("distance").asText());
        assertEquals(16, body.path("vectors").path("semantic").path("hnsw_config").path("m").asInt());
        assertEquals(128, body.path("vectors").path("semantic").path("hnsw_config").path("ef_construct").asInt());
        assertEquals("idf", body.path("sparse_vectors").path("bm25").path("modifier").asText());
        assertTrue(body.path("on_disk_payload").asBoolean());
    }

    @Test
    void createBodyRejectsImpossibleDimension() {
        assertThrows(PolicyRagException.class, () -> PolicyRagCollection.createBody(8));
        assertThrows(PolicyRagException.class, () -> PolicyRagCollection.createBody(16384));
    }

    @Test
    void indexBodyUsesKeywordAndIntegerSchema() {
        assertEquals("keyword", PolicyRagCollection.indexBody("productCode", false).path("field_schema").asText());
        assertEquals("integer", PolicyRagCollection.indexBody("part", true).path("field_schema").asText());
        assertEquals("part", PolicyRagCollection.indexBody("part", true).path("field_name").asText());
    }

    @Test
    void parseReadsVectorSizePointsAndIndexes() throws Exception {
        JsonNode node = PolicyRagUtil.JSON.readTree("""
                {"status":"green","points_count":25,
                 "config":{"params":{"vectors":{"semantic":{"size":1024,"distance":"Cosine"}},
                                     "sparse_vectors":{"bm25":{"modifier":"idf"}}}},
                 "payload_schema":{"kind":{},"productCode":{},"part":{}}}
                """);
        PolicyRagCollection.Info info = PolicyRagCollection.parse(node);
        assertTrue(info.exists());
        assertEquals(1024, info.size().intValue());
        assertEquals("Cosine", info.distance());
        assertEquals("idf", info.sparse());
        assertEquals(25L, info.points().longValue());
        assertEquals("green", info.status());
        assertEquals(Set.of("kind", "productCode", "part"), info.indexes());
    }

    @Test
    void parseHandlesMissingCollection() {
        PolicyRagCollection.Info info = PolicyRagCollection.parse(null);
        assertFalse(info.exists());
        assertNull(info.size());
        assertNull(info.sparse());
        assertTrue(info.indexes().isEmpty());
    }

    @Test
    void compatibilityRequiresCosineDistanceAndIdfSparseVector() throws Exception {
        PolicyRagCollection.requireCompatible(info("Cosine", "idf"));
        assertThrows(PolicyRagException.class, () -> PolicyRagCollection.requireCompatible(info("Dot", "idf")));
        assertThrows(PolicyRagException.class, () -> PolicyRagCollection.requireCompatible(info("Cosine", null)));
        assertThrows(PolicyRagException.class, () -> PolicyRagCollection.requireCompatible(info("Cosine", "none")));
    }

    @Test
    void readinessRequiresStructureDimensionAndCompleteChunks() {
        PolicyRagCollection.Info info = info("Cosine", "idf", 1024, 25L);
        assertTrue(PolicyRagCollection.ready(info, 1024, chunks(25, 25, 0, 0, 0, 0)));
        assertFalse(PolicyRagCollection.ready(info, 768, chunks(25, 25, 0, 0, 0, 0)));
        assertFalse(PolicyRagCollection.ready(info("Dot", "idf", 1024, 25L), 1024, chunks(25, 25, 0, 0, 0, 0)));
        assertFalse(PolicyRagCollection.ready(info("Cosine", null, 1024, 25L), 1024, chunks(25, 25, 0, 0, 0, 0)));
        // 点数大于零但少了片段，同样不算就绪。
        assertFalse(PolicyRagCollection.ready(info, 1024, chunks(25, 4, 0, 0, 21, 0)));
    }

    @Test
    void chunkComparisonFlagsMissingDigestDriftAndUnexpected() {
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("STD-1.0-1", "d1");
        expected.put("STD-1.0-2", "d2");
        expected.put("STD-1.0-3", "d3");
        List<PolicyRagCollection.Stored> stored = List.of(
                new PolicyRagCollection.Stored("STD-1.0-1", "d1", "current"),
                new PolicyRagCollection.Stored("STD-1.0-2", "d2-old", "current"),
                new PolicyRagCollection.Stored("STD-1.0-9", "d9", "current"),
                new PolicyRagCollection.Stored("STD-1.0-3", "d3", "old"));
        PolicyRagCollection.Chunks chunks = PolicyRagCollection.compare(expected, stored, "current");
        assertEquals(3, chunks.expected());
        assertEquals(3, chunks.current());
        assertEquals(1, chunks.stale());
        assertEquals(1, chunks.unexpected());
        assertEquals(1, chunks.missing());
        assertEquals(1, chunks.digestMismatch());
        assertEquals(List.of("STD-1.0-3"), chunks.missingIds());
        assertFalse(chunks.complete());
    }

    @Test
    void chunkComparisonRejectsMixedFingerprintsEvenWhenCountMatches() {
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("STD-1.0-1", "d1");
        expected.put("STD-1.0-2", "d2");
        assertTrue(PolicyRagCollection.compare(expected, List.of(
                new PolicyRagCollection.Stored("STD-1.0-1", "d1", "current"),
                new PolicyRagCollection.Stored("STD-1.0-2", "d2", "current")), "current").complete());
        assertTrue(PolicyRagCollection.compare(expected, List.of(
                new PolicyRagCollection.Stored("STD-1.0-1", "d1", "current"),
                new PolicyRagCollection.Stored("STD-1.0-2", "d2", "current")), "current").complete());
        // 新旧模型数据共存时总量仍然够，但只覆盖了一半条款，必须判为未就绪。
        PolicyRagCollection.Chunks mixed = PolicyRagCollection.compare(expected, List.of(
                new PolicyRagCollection.Stored("STD-1.0-1", "d1", "current"),
                new PolicyRagCollection.Stored("STD-1.0-2", "d2-legacy", "legacy")), "current");
        assertEquals(1, mixed.stale());
        assertEquals(1, mixed.missing());
        assertFalse(mixed.complete());
    }

    private static PolicyRagCollection.Chunks chunks(int expected, int current, int stale, int unexpected,
            int missing, int mismatch) {
        return new PolicyRagCollection.Chunks(expected, current, stale, unexpected, missing, mismatch, List.of());
    }

    private static PolicyRagCollection.Info info(String distance, String sparse) {
        return info(distance, sparse, 1024, 25L);
    }

    private static PolicyRagCollection.Info info(String distance, String sparse, Integer size, Long points) {
        return new PolicyRagCollection.Info(true, size, distance, sparse, points, "green",
                Set.of("kind", "productCode", "version", "profile", "source", "part"));
    }
}
