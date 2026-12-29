package com.qiheng.erp.ai.capability.knowledge.domain;

/**
 * 领域知识 ES 索引定义，与 docs/plans/domain-rag-v1/index.json 保持一致。
 */
public final class DomainIndexSchema {

    public static final String DEFINITION = """
            {
              "settings": {
                "number_of_shards": 1,
                "number_of_replicas": 0
              },
              "mappings": {
                "dynamic": "strict",
                "_meta": { "managed_by": "erp-domain-rag" },
                "properties": {
                  "chunkId": { "type": "long" },
                  "documentId": { "type": "long" },
                  "parentId": { "type": "long" },
                  "content": {
                    "type": "text",
                    "analyzer": "ik_max_word",
                    "search_analyzer": "ik_smart"
                  },
                  "contentHash": { "type": "keyword" },
                  "domain": { "type": "keyword" },
                  "status": { "type": "integer" },
                  "embeddingModel": { "type": "keyword" },
                  "embedding": {
                    "type": "dense_vector",
                    "dims": 1024,
                    "index": true,
                    "similarity": "cosine"
                  }
                }
              }
            }
            """;

    public static final String CONTENT_FIELDS = "content";
    public static final String EMBEDDING_FIELD = "embedding";

    private DomainIndexSchema() {
    }
}
