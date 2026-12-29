package com.qiheng.erp.ai.capability.knowledge.metric;

/** ai_metric 索引 Mapping：写入 ik_max_word，查询 ik_smart。 */
public final class MetricIndexSchema {

    public static final String DEFINITION = """
            {
              "settings": {
                "number_of_shards": 1,
                "number_of_replicas": 0
              },
              "mappings": {
                "dynamic": "strict",
                "properties": {
                  "id": {"type": "long"},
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
                  "keywords": {
                    "type": "text",
                    "analyzer": "ik_max_word",
                    "search_analyzer": "ik_smart"
                  },
                  "description": {
                    "type": "text",
                    "analyzer": "ik_max_word",
                    "search_analyzer": "ik_smart"
                  },
                  "moduleCode": {"type": "keyword"},
                  "status": {"type": "integer"},
                  "version": {"type": "integer"}
                }
              }
            }
            """;

    private MetricIndexSchema() {
    }
}
