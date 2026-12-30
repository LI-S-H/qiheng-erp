package com.qiheng.erp.ai.agent.knowledge.guard;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessKnowledge;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 业务写操作知识门禁结果：放行时不产生 ToolResponse；未放行时 executed=false 并按方案 13.5 包装
 * NEED_PREREQUISITE_KNOWLEDGE（不暴露内部 ID、版本与业务编码）。
 */
public final class ProcessGuardResult {

    public static final String STATUS_OK = "OK";
    public static final String STATUS_NEED = "NEED_PREREQUISITE_KNOWLEDGE";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final boolean allowed;
    private final String status;
    private final String message;
    private final String content;
    private final List<ProcessKnowledge> admittedRules;
    private final String processCode;
    private final String operationCode;
    private final boolean temporaryProvided;
    private final List<String> warnings;

    private ProcessGuardResult(boolean allowed, String status, String message, String content,
                               List<ProcessKnowledge> admittedRules, String processCode, String operationCode,
                               boolean temporaryProvided, List<String> warnings) {
        this.allowed = allowed;
        this.status = status;
        this.message = message;
        this.content = content;
        this.admittedRules = admittedRules == null ? List.of() : List.copyOf(admittedRules);
        this.processCode = processCode;
        this.operationCode = operationCode;
        this.temporaryProvided = temporaryProvided;
        this.warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }

    public static ProcessGuardResult allowed(String processCode, String operationCode) {
        return allowed(processCode, operationCode, false);
    }

    /** temporaryProvided=true 表示本次放行依赖预算满时本次任务已提供的临时规则凭证。 */
    public static ProcessGuardResult allowed(String processCode, String operationCode, boolean temporaryProvided) {
        return new ProcessGuardResult(true, STATUS_OK, null, null, List.of(), processCode, operationCode,
                temporaryProvided, List.of());
    }

    public static ProcessGuardResult need(String message, String content, List<ProcessKnowledge> admittedRules,
                                          String processCode, String operationCode, boolean temporaryProvided,
                                          List<String> warnings) {
        return new ProcessGuardResult(false, STATUS_NEED, message, content, admittedRules, processCode,
                operationCode, temporaryProvided, warnings);
    }

    public boolean allowed() {
        return allowed;
    }

    public String status() {
        return status;
    }

    public String message() {
        return message;
    }

    public String content() {
        return content;
    }

    public List<ProcessKnowledge> admittedRules() {
        return admittedRules;
    }

    public String processCode() {
        return processCode;
    }

    public String operationCode() {
        return operationCode;
    }

    public boolean temporaryProvided() {
        return temporaryProvided;
    }

    public List<String> warnings() {
        return warnings;
    }

    /** 工具响应 JSON：只包含状态、是否执行、说明与规则正文，不含内部 ID/版本/编码。 */
    public String toToolResponseJson() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", status);
        payload.put("executed", false);
        if (message != null && !message.isBlank()) {
            payload.put("message", message);
        }
        if (content != null && !content.isBlank()) {
            payload.put("content", content);
        }
        try {
            return MAPPER.writeValueAsString(payload);
        } catch (Exception error) {
            return "{\"status\":\"NEED_PREREQUISITE_KNOWLEDGE\",\"executed\":false}";
        }
    }

    /** 同一批调用中未执行的其他工具响应。 */
    public static String notExecutedInBatchJson() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", "NOT_EXECUTED");
        payload.put("executed", false);
        payload.put("message", "同批其他操作需要先补充操作流程知识，本次操作未执行，请阅读规则后重新发起。");
        try {
            return MAPPER.writeValueAsString(payload);
        } catch (Exception error) {
            return "{\"status\":\"NOT_EXECUTED\",\"executed\":false}";
        }
    }
}
