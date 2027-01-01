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
                .isEqualTo("f5cbecde42fe6dda5c1a6ad80d6471b832594563045d651fbe5a860112ef4a25");
        assertThat(sha256(DomainRerankPrompt.SYSTEM_PROMPT))
                .isEqualTo("045a8b9c531c26b5751b2d6f9eddc700776a1c9919bba6c91dcfe8123f977eca");
        assertThat(DomainQueryPrompt.SYSTEM_PROMPT)
                .contains("不要回答用户，不执行操作")
                .contains("只输出合法 JSON")
                .contains("批准与实际执行", "纯操作限制", "forceSearch=true")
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
