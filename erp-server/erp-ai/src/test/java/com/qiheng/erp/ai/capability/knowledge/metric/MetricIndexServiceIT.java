package com.qiheng.erp.ai.capability.knowledge.metric;

import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import com.qiheng.erp.ai.infrastructure.config.properties.AiMetricProperties;
import com.qiheng.erp.search.SearchDocumentService;
import com.qiheng.erp.search.SearchException;
import com.qiheng.erp.search.SearchFilters;
import com.qiheng.erp.search.SearchScope;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.Mockito;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

/** 真实 MySQL + ES 9.5.9/IK 验证指标索引初始化、重建、增量、停用、删除和失败重试。 */
@EnabledIfEnvironmentVariable(named = "ERP_METRIC_IT", matches = "true")
class MetricIndexServiceIT {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private MetricIntegrationSupport support;
    private MetricIndexService service;
    private AiMetricProperties properties;

    @BeforeEach
    void setUp() throws Exception {
        String alias = "ai_metric_it_" + System.currentTimeMillis() + "_" + SEQ.incrementAndGet();
        support = new MetricIntegrationSupport(alias,
                System.getenv().getOrDefault("ERP_SEARCH_ES_URL", "http://127.0.0.1:9200"));
        support.deleteTestRows();
        support.insertMetric(9001, "集成测试指标甲", "[\"测试甲别名\"]", "[\"集成测试词\"]",
                "集成测试用途甲", "数量甲", "[]", "[\"要求甲\"]", "件", "warehouse", 1, 1, 0);
        support.insertMetric(9002, "集成测试指标乙", "[]", "[\"销售测试词\"]",
                "集成测试用途乙", "数量乙", "[]", "[\"要求乙\"]", "件", "sales", 1, 1, 0);
        support.insertMetric(9003, "集成测试停用指标", "[]", "[\"停用测试词\"]",
                "集成测试用途停用", "数量丙", "[]", "[]", "件", "warehouse", 0, 1, 0);
        support.insertMetric(9004, "集成测试已删除指标", "[]", "[\"删除测试词\"]",
                "集成测试用途删除", "数量丁", "[]", "[]", "件", "warehouse", 1, 1, 1);
        support.insertMetric(9005, "集成测试待删除指标", "[]", "[\"待删测试词\"]",
                "集成测试用途待删", "数量戊", "[]", "[]", "件", "warehouse", 1, 1, 0);
        properties = new AiMetricProperties(true, alias, 10, 5f, 4f, 3f, 1f, 2, 20, 12000,
                30, 3, true, 256, 5000, null,
                new AiMetricProperties.Fusion(5, 0.5, 0.3, 0.2, 0.0, 0.7, 4), false);
        service = new MetricIndexService(support.mapper, support.indices, support.documents, properties);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (support == null) {
            return;
        }
        try {
            support.deleteTestRows();
        } finally {
            support.close();
        }
    }

    @Test
    void rebuildSyncDisableDeleteAndFailureRetry() throws Exception {
        MetricSyncReport rebuild = service.rebuildAll();
        assertThat(rebuild.success()).as(rebuild.error() + " " + rebuild.failures()).isTrue();
        long expected = support.countNotDeleted();
        assertThat(rebuild.total()).isEqualTo((int) expected);
        assertThat(support.indices.aliasExists(support.alias)).isTrue();
        assertThat(support.indices.count(support.alias)).isEqualTo(expected);
        List<String> physical = support.indices.aliasIndices(support.alias);
        assertThat(physical).hasSize(1);
        assertThat(support.indices.getMapping(support.alias).toString())
                .contains("ik_max_word", "moduleCode");

        // 重建后真实检索：仓库权限只能看到 warehouse 指标，停用/删除不可见
        var warehouse = SearchScope.forModules("moduleCode", List.of("warehouse"), false);
        var hits = support.search.keywordSearch(com.qiheng.erp.search.KeywordSearchRequest.builder()
                .index(support.alias).query("集成测试词")
                .field("name", 5f).field("aliases", 4f).field("keywords", 3f).field("description", 1f)
                .filter(SearchFilters.eq("status", 1))
                .sourceFields(List.of("id", "name", "moduleCode", "status", "version")).topK(10).build(),
                warehouse, MetricDocument.class);
        assertThat(hits.hits()).extracting(hit -> hit.source().id()).contains(9001L, 9005L)
                .doesNotContain(9002L, 9003L, 9004L);
        assertThat(support.documents.getDocument(support.alias, "9003", MetricDocument.class).status()).isZero();
        assertThat(support.documents.getDocument(support.alias, "9004", MetricDocument.class)).isNull();

        // 版本更新后增量同步；旧版本写入被 ES 拒绝
        support.updateVersionAndName(9001, "集成测试指标甲更新", 2);
        var sync = service.syncByIds(List.of(9001L));
        assertThat(sync.success()).as(sync.error() + " " + sync.failures()).isTrue();
        assertThat(support.documents.getDocument(support.alias, "9001", MetricDocument.class).version()).isEqualTo(2);
        var stale = support.documents.bulkIndex(support.alias, List.of(
                new SearchDocumentService.IndexedDocument("9001",
                        new MetricDocument(9001L, "旧版本", List.of(), List.of(), "旧", "warehouse", 1, 1), 1L)));
        assertThat(stale.failures()).extracting(SearchDocumentService.BulkFailure::id).contains("9001");

        // 停用同步：写入 status=0 和最新版本，检索不再召回
        support.updateMetric(9002, "集成测试指标乙", "集成测试用途乙", 0, 2, 0);
        var disabled = service.syncDisabled(List.of(9002L));
        assertThat(disabled.success()).isTrue();
        MetricDocument disabledDoc = support.documents.getDocument(support.alias, "9002", MetricDocument.class);
        assertThat(disabledDoc.status()).isZero();
        assertThat(disabledDoc.version()).isEqualTo(2);

        // 删除同步：已逻辑删除的文档移除；未标记删除的 ID 被拒绝且保留
        support.updateMetric(9005, "集成测试待删除指标", "集成测试用途待删", 1, 2, 1);
        var deleted = service.syncDeleted(List.of(9005L));
        assertThat(deleted.success()).isTrue();
        assertThat(deleted.deleted()).isEqualTo(1);
        assertThat(support.documents.getDocument(support.alias, "9005", MetricDocument.class)).isNull();
        var rejected = service.syncDeleted(List.of(9001L));
        assertThat(rejected.success()).isFalse();
        assertThat(rejected.failures()).singleElement()
                .satisfies(item -> assertThat(item.reason()).contains("尚未在 MySQL 标记删除"));
        assertThat(support.documents.getDocument(support.alias, "9001", MetricDocument.class)).isNotNull();

        // 失败记录与重试：模拟一次 ES 写入故障后确认失败项可追踪、可重试恢复
        SearchDocumentService spy = Mockito.spy(support.documents);
        doThrow(new SearchException("模拟ES写入故障")).doCallRealMethod()
                .when(spy).bulkIndex(eq(support.alias), anyList(), anyBoolean());
        MetricIndexService flaky = new MetricIndexService(support.mapper, support.indices, spy, properties);
        support.updateVersionAndName(9001, "集成测试指标甲三次", 3);
        var failed = flaky.syncByIds(List.of(9001L));
        assertThat(failed.success()).isFalse();
        assertThat(failed.failures()).singleElement().satisfies(item -> {
            assertThat(item.id()).isEqualTo(9001L);
            assertThat(item.reason()).contains("模拟ES写入故障");
        });
        assertThat(flaky.failures()).extracting(MetricSyncReport.Failure::id).contains(9001L);
        var retried = flaky.retryFailed();
        assertThat(retried.success()).as(retried.error() + " " + retried.failures()).isTrue();
        assertThat(flaky.failures()).isEmpty();
        assertThat(support.documents.getDocument(support.alias, "9001", MetricDocument.class).version()).isEqualTo(3);
    }
}
