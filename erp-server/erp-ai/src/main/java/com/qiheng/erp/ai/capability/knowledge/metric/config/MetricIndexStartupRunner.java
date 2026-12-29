package com.qiheng.erp.ai.capability.knowledge.metric.config;

import com.qiheng.erp.ai.capability.knowledge.metric.MetricIndexService;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricSyncReport;
import com.qiheng.erp.ai.infrastructure.config.properties.AiMetricProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;

/**
 * 启动时初始化指标索引：别名不存在或为空时从 MySQL 全量重建；已有数据不覆盖。
 * 启动失败只记录告警，不阻塞 ERP 其他模块启动。
 */
public final class MetricIndexStartupRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(MetricIndexStartupRunner.class);
    private final MetricIndexService indices;
    private final AiMetricProperties properties;

    public MetricIndexStartupRunner(MetricIndexService indices, AiMetricProperties properties) {
        this.indices = indices;
        this.properties = properties;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!properties.enabled() || !properties.startupSync()) {
            return;
        }
        try {
            MetricSyncReport report = indices.initializeForStartup();
            if (report.success()) {
                log.info("指标索引启动检查完成 action={} alias={} total={} succeeded={} tookMs={}",
                        report.action(), report.alias(), report.total(), report.succeeded(), report.tookMillis());
            } else {
                log.warn("指标索引启动检查未完成 action={} alias={} error={} failed={}",
                        report.action(), report.alias(), report.error(), report.failures().size());
            }
        } catch (RuntimeException error) {
            log.warn("指标索引启动检查异常 errorType={}", error.getClass().getSimpleName());
        }
    }
}
