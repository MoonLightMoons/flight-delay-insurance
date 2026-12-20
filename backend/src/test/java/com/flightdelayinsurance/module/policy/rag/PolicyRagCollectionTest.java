package com.flightdelayinsurance.module.policy.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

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
    void readinessRequiresStructureDimensionAndFingerprint() {
        PolicyRagCollection.Info info = info("Cosine", "idf", 1024, 25L);
        assertTrue(PolicyRagCollection.ready(info, 1024, "abc", "abc"));
        assertFalse(PolicyRagCollection.ready(info, 768, "abc", "abc"));
        assertFalse(PolicyRagCollection.ready(info, 1024, "abc", "def"));
        assertFalse(PolicyRagCollection.ready(info("Dot", "idf", 1024, 25L), 1024, "abc", "abc"));
        assertFalse(PolicyRagCollection.ready(info("Cosine", null, 1024, 25L), 1024, "abc", "abc"));
        assertFalse(PolicyRagCollection.ready(info("Cosine", "idf", 1024, 0L), 1024, "abc", "abc"));
    }

    private static PolicyRagCollection.Info info(String distance, String sparse) {
        return info(distance, sparse, 1024, 25L);
    }

    private static PolicyRagCollection.Info info(String distance, String sparse, Integer size, Long points) {
        return new PolicyRagCollection.Info(true, size, distance, sparse, points, "green",
                Set.of("kind", "productCode", "version", "profile", "source", "part"));
    }
}
