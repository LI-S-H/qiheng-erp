package com.qiheng.erp.ai.capability.knowledge.domain;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;

class DomainPromptSnapshotTest {

    @Test
    void queryAndRerankPromptsMatchLockedSnapshotsAndStayIndependent() throws Exception {
        assertThat(sha256(DomainQueryPrompt.SYSTEM_PROMPT))
                .isEqualTo("ca3a9965001e821776c0716d4f0a30d4f41f53147b140593f0423c91ac3d891c");
        assertThat(sha256(DomainRerankPrompt.SYSTEM_PROMPT))
                .isEqualTo("881ee31a61f15266bdfdc8587b84b7d2b45e88350ba283b2e08aa50ad646e822");
        assertThat(DomainQueryPrompt.SYSTEM_PROMPT)
                .contains("不要回答用户，不要调用工具")
                .contains("只输出一个合法 JSON 对象")
                .contains("审批通过", "业务名称", "不能说已退回")
                .doesNotContain("scores", "相关性评分器");
        assertThat(DomainRerankPrompt.SYSTEM_PROMPT)
                .contains("不要回答问题，不要选出赢家，不要筛除候选，不要改写原文")
                .contains("顶层只有 scores 数组")
                .doesNotContain("needRetrieval", "rewrittenQuery 为一句非空");
        assertThat(DomainQueryPrompt.SYSTEM_PROMPT).isNotEqualTo(DomainRerankPrompt.SYSTEM_PROMPT);
        assertThat(DomainQueryPrompt.SNAPSHOT_SHA256).isEqualTo(sha256(DomainQueryPrompt.SYSTEM_PROMPT));
        assertThat(DomainRerankPrompt.SNAPSHOT_SHA256).isEqualTo(sha256(DomainRerankPrompt.SYSTEM_PROMPT));
    }

    private String sha256(String text) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
    }
}
