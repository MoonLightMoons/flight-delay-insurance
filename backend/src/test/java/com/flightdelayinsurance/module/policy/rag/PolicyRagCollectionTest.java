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
        assertEquals(25L, info.points().longValue());
        assertEquals("green", info.status());
        assertEquals(Set.of("kind", "productCode", "part"), info.indexes());
    }

    @Test
    void parseHandlesMissingCollection() {
        PolicyRagCollection.Info info = PolicyRagCollection.parse(null);
        assertFalse(info.exists());
        assertNull(info.size());
        assertTrue(info.indexes().isEmpty());
    }
}
