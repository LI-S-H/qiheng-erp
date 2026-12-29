package com.qiheng.erp.ai.capability.knowledge.process.index;

/** 操作流程知识 ES 索引定义：独立物理索引 + 别名，不存完整 Markdown 正文。 */
public final class ProcessIndexSchema {

    public static final String MANAGED_BY = "erp-process-rag";

    private ProcessIndexSchema() {
    }

    public static String definition(int dimensions, String embeddingModel) {
        if (dimensions < 1) {
            throw new IllegalArgumentException("向量维度必须大于零");
        }
        String model = (embeddingModel == null ? "" : embeddingModel).replace("\\", "\\\\").replace("\"", "\\\"");
        return """
                {
                  "settings": {
                    "number_of_shards": 1,
                    "number_of_replicas": 0
                  },
                  "mappings": {
                    "dynamic": "strict",
                    "_meta": {
                      "managed_by": "erp-process-rag",
                      "embedding_model": "%s"
                    },
                    "properties": {
                      "id": {"type": "long"},
                      "knowledgeType": {"type": "keyword"},
                      "name": {
                        "type": "text",
                        "analyzer": "ik_max_word",
                        "search_analyzer": "ik_smart",
                        "fields": {"keyword": {"type": "keyword"}}
                      },
                      "aliases": {
                        "type": "text",
                        "analyzer": "ik_max_word",
                        "search_analyzer": "ik_smart",
                        "fields": {"keyword": {"type": "keyword"}}
                      },
                      "description": {
                        "type": "text",
                        "analyzer": "ik_max_word",
                        "search_analyzer": "ik_smart"
                      },
                      "embedding": {
                        "type": "dense_vector",
                        "dims": %d,
                        "index": true,
                        "similarity": "cosine"
                      },
                      "version": {"type": "integer"},
                      "status": {"type": "integer"}
                    }
                  }
                }
                """.formatted(model, dimensions);
    }
}
