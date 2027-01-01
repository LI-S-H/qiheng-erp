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
                .isEqualTo("12da45ce03665b065d362ce836ee89f021498dbd2e86b84ad5c186de9b384bb6");
        assertThat(sha256(DomainRerankPrompt.SYSTEM_PROMPT))
                .isEqualTo("045a8b9c531c26b5751b2d6f9eddc700776a1c9919bba6c91dcfe8123f977eca");
        assertThat(DomainQueryPrompt.SYSTEM_PROMPT)
                .contains("不要回答用户，不要调用工具")
                .contains("只输出一个合法 JSON 对象")
                .contains("审批通过", "业务名称", "不能说已退回")
                .doesNotContain("scores", "相关性评分器");
        assertThat(DomainRerankPrompt.SYSTEM_PROMPT)
                .contains("1.00、0.80、0.60、0.30、0.05")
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
