package com.qiheng.erp.ai.capability.knowledge.common.model;

/**
 * 因上下文预算未注入正文的知识提示项；仅含补读所需 ID、名称、版本和是否更新，不携带正文。
 */
public record KnowledgeOmissionHint(long id, String name, int version, boolean updated) {

    public KnowledgeOmissionHint {
        name = name == null ? "" : name.strip();
        version = Math.max(0, version);
    }
}
