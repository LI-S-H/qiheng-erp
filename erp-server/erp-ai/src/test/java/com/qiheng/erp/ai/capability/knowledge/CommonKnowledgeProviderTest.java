package com.qiheng.erp.ai.capability.knowledge;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CommonKnowledgeProviderTest {

    @Test
    void onlySharedSqlRulesAreLoaded() throws Exception {
        var provider = CommonKnowledgeProvider.load();
        String rules = provider.getKnowledge();
        assertThat(rules).contains("×100", "分", "快照", "逻辑删除", "confirmed_at", "approved_at", "跨单位")
                .doesNotContain("真实库统计", "各模块", ".md", "TEST_", "2026-", "supplier_product");
        assertThat(provider.getKnowledge()).isSameAs(rules);
    }
}
