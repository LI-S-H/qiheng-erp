package com.qiheng.erp.ai.agent.knowledge.guard;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime;
import com.qiheng.erp.ai.agent.knowledge.renderer.ProcessKnowledgeRenderer;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessContextState;
import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessKnowledge;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiProcessKnowledge;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiProcessKnowledgeMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 业务写操作执行前知识门禁：按工具绑定直接从 MySQL 精确读取流程与操作规则（不经过 ES、向量、
 * RRF 或小模型判断）；缺失或版本过期时不执行业务，返回规则正文并请求模型重新理解。
 *
 * <p>规则可写入权威 Map 时受控加入 processContext；预算已满时不写 Map，仅在本次受控任务中
 * 记录已提供的规则版本（runId + 业务参数摘要），版本变化或任务切换后失效，并限制补漏次数。
 * 普通搜索工具结果不形成放行凭证。</p>
 */
public final class ProcessKnowledgeGuard {

    private static final Logger log = LoggerFactory.getLogger(ProcessKnowledgeGuard.class);
    private static final int MAX_TEMP_ATTEMPTS = 3;
    private static final ObjectMapper CANONICAL = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    private final AiProcessKnowledgeMapper mapper;
    private final ProcessOperationRegistry registry;
    private final AiProcessKnowledgeProperties properties;

    public ProcessKnowledgeGuard(AiProcessKnowledgeMapper mapper, ProcessOperationRegistry registry,
                                 AiProcessKnowledgeProperties properties) {
        this.mapper = mapper;
        this.registry = registry;
        this.properties = properties;
    }

    public boolean isWriteTool(String toolName) {
        return registry.isWriteTool(toolName);
    }

    /** 业务实际执行完成后清理预算已满时使用的临时规则凭证；拒绝/失败/新任务由任务切换自然失效。 */
    public void consumeTemp(ProcessKnowledgeRuntime runtime, String toolName, Map<String, Object> arguments) {
        if (runtime == null || !registry.isWriteTool(toolName)) {
            return;
        }
        runtime.clearGuardTemp(toolName, businessKey(arguments));
    }

    /**
     * 执行门禁检查。
     *
     * @param toolName 业务写工具名称
     * @param arguments 工具参数（可信解析结果）
     * @param runtime 当前主智能体流程运行上下文
     * @param runId 当前运行/任务标识，用于限定预算满时临时记录的有效范围
     * @return 放行或 NEED_PREREQUISITE_KNOWLEDGE 结果
     */
    public ProcessGuardResult check(String toolName, Map<String, Object> arguments,
                                    ProcessKnowledgeRuntime runtime, String runId) {
        ProcessKnowledgeRuntime effective = runtime == null
                ? new ProcessKnowledgeRuntime(ProcessKnowledgeRuntime.AGENT_MAIN, Map.of(),
                properties.context().maxTokens(), properties.context().overflowTokens(), List.of(), false,
                Set.of(), Set.of(), List.of()) : runtime;
        Optional<ProcessOperationRegistry.Binding> bindingOpt = registry.resolve(toolName, arguments);
        if (bindingOpt.isEmpty()) {
            return ProcessGuardResult.need("无法确定本次操作对应的业务流程，本次操作尚未执行，请先确认业务对象。",
                    null, List.of(), null, null, false, List.of("无法解析工具绑定或退货方向"));
        }
        ProcessOperationRegistry.Binding binding = bindingOpt.get();
        String businessKey = businessKey(arguments);
        effective.cleanGuardTempForTool(toolName, businessKey);

        List<AiProcessKnowledge> rows;
        try {
            rows = mapper.selectEnabledRules(binding.processCode(), binding.operationCode());
        } catch (RuntimeException error) {
            log.warn("流程知识门禁规则目录不可用 tool={} errorType={}", toolName,
                    error.getClass().getSimpleName());
            return ProcessGuardResult.need("操作流程知识暂不可用，本次业务操作尚未执行，请稍后重试。", null,
                    List.of(), binding.processCode(), binding.operationCode(), false,
                    List.of("规则目录不可用"));
        }
        AiProcessKnowledge processRule = findRule(rows, "PROCESS", binding.processCode(), "");
        AiProcessKnowledge operationRule = findRule(rows, "OPERATION", binding.processCode(),
                binding.operationCode());
        if (processRule == null || operationRule == null) {
            return ProcessGuardResult.need("必要操作规则未配置完整，本次业务操作尚未执行，请联系管理员补充操作流程知识。",
                    null, List.of(), binding.processCode(), binding.operationCode(), false,
                    List.of("流程规则或操作规则缺失"));
        }
        List<AiProcessKnowledge> required = List.of(processRule, operationRule);
        Map<Long, ProcessKnowledge> current = effective.contextMap();
        List<AiProcessKnowledge> missing = new ArrayList<>();
        for (AiProcessKnowledge rule : required) {
            ProcessKnowledge present = current.get(rule.getId());
            if (present == null || present.version() != rule.getVersion() || !present.isEnabled()
                    || !Objects.equals(present.knowledgeType(), rule.getKnowledgeType())) {
                missing.add(rule);
            }
        }
        if (missing.isEmpty()) {
            effective.clearGuardTemp(toolName, businessKey);
            return ProcessGuardResult.allowed(binding.processCode(), binding.operationCode());
        }
        String label = operationLabel(operationRule.getName());
        String message = "本次" + label + "操作尚未执行，请先阅读以下操作规则，并重新确认操作条件。";
        List<ProcessKnowledge> missingKnowledge = missing.stream().map(ProcessContextState::fromEntity).toList();
        String content = renderRules(missing);
        Map<Long, ProcessKnowledge> trial = new LinkedHashMap<>(effective.contextMap());
        for (ProcessKnowledge item : missingKnowledge) {
            trial.put(item.id(), item);
        }
        // 与正式渲染使用同一预算/宽限/提示语义，只有 Renderer 实际纳入正文的规则才受控写入 Map。
        ProcessKnowledgeRenderer.Rendered trialRendered = ProcessKnowledgeRenderer.render(
                new ArrayList<>(trial.values()), effective.maxTokens(), effective.overflowTokens(), -1,
                effective.notices(), effective.promptOmitted());
        boolean allRendered = missingKnowledge.stream()
                .allMatch(item -> trialRendered.includedIds().contains(item.id()));
        if (allRendered) {
            for (ProcessKnowledge item : missingKnowledge) {
                effective.admitKnowledge(item);
            }
            effective.clearGuardTemp(toolName, businessKey);
            return ProcessGuardResult.need(message, content, missingKnowledge, binding.processCode(),
                    binding.operationCode(), false, List.of());
        }
        // 预算已满：不写入 Map，按方案 13.6 使用本次任务受控临时记录。
        Map<String, Object> existing = effective.guardTemp(toolName, businessKey);
        int processVersion = processRule.getVersion() == null ? 0 : processRule.getVersion();
        int operationVersion = operationRule.getVersion() == null ? 0 : operationRule.getVersion();
        if (existing != null && sameTask(existing, runId, binding, processVersion, operationVersion)) {
            // 预算已满时的临时凭证在真正执行成功前保留：预检放行后还要经过人工确认/实际写入前复核，
            // 执行成功后由调用方 consumeTemp 清理，避免确认阶段丢失凭证导致重复补规则。
            // 预算已满时复用本次任务临时规则凭证放行，Trace 需标记 temporaryProvided=true。
            return ProcessGuardResult.allowed(binding.processCode(), binding.operationCode(), true);
        }
        int attempts = existing != null && sameRun(existing, runId) ? intValue(existing.get("attempts")) + 1 : 1;
        if (attempts > MAX_TEMP_ATTEMPTS) {
            return ProcessGuardResult.need("操作规则补充次数已达上限，本次" + label + "操作尚未执行，请稍后重试。",
                    null, List.of(), binding.processCode(), binding.operationCode(), false,
                    List.of("临时规则补漏次数达到上限"));
        }
        effective.putGuardTemp(toolName, businessKey, runId == null ? "" : runId, binding.processCode(),
                binding.operationCode(), processVersion, operationVersion, attempts);
        return ProcessGuardResult.need(message, content, List.of(), binding.processCode(), binding.operationCode(),
                true, List.of());
    }

    /** 从 Checkpoint State 恢复门禁使用的流程运行上下文（含临时记录）。 */
    public ProcessKnowledgeRuntime runtimeFromState(Map<String, Object> state, ObjectMapper objectMapper) {
        Map<String, Object> values = state == null ? Map.of() : state;
        Map<Long, ProcessKnowledge> knowledge = ProcessContextState.read(
                values.get(ProcessKnowledgeRuntime.STATE_KEY), objectMapper);
        ProcessKnowledgeRuntime runtime = new ProcessKnowledgeRuntime(ProcessKnowledgeRuntime.AGENT_MAIN,
                knowledge, properties.context().maxTokens(), properties.context().overflowTokens(), List.of(),
                false, Set.of(), Set.of(), List.of());
        runtime.restoreGuardTemp(values.get(ProcessKnowledgeRuntime.GUARD_TEMP_STATE_KEY));
        return runtime;
    }

    /** 工具参数摘要：参数对应的业务对象变化时临时记录失效；不信任模型提供的知识 ID/业务编码。 */
    public static String businessKey(Map<String, Object> arguments) {
        try {
            return sha256(CANONICAL.writeValueAsString(arguments == null ? Map.of() : arguments));
        } catch (Exception error) {
            return sha256(String.valueOf(arguments));
        }
    }

    private static boolean sameTask(Map<String, Object> existing, String runId,
                                    ProcessOperationRegistry.Binding binding, int processVersion,
                                    int operationVersion) {
        return sameRun(existing, runId)
                && Objects.equals(existing.get("processCode"), binding.processCode())
                && Objects.equals(existing.get("operationCode"), binding.operationCode())
                && intValue(existing.get("processVersion")) == processVersion
                && intValue(existing.get("operationVersion")) == operationVersion;
    }

    private static boolean sameRun(Map<String, Object> existing, String runId) {
        String recordRun = existing.get("runId") == null ? "" : String.valueOf(existing.get("runId"));
        return recordRun.equals(runId == null ? "" : runId);
    }

    private static AiProcessKnowledge findRule(List<AiProcessKnowledge> rows, String type, String processCode,
                                               String operationCode) {
        if (rows == null) {
            return null;
        }
        for (AiProcessKnowledge row : rows) {
            if (row == null || row.getId() == null || row.getId() <= 0 || row.getVersion() == null
                    || row.getVersion() < 1 || row.getStatus() == null || row.getStatus() != 1
                    || row.getContent() == null || row.getContent().isBlank()) {
                continue;
            }
            if (Objects.equals(row.getKnowledgeType(), type)
                    && Objects.equals(row.getProcessCode(), processCode)
                    && Objects.equals(row.getOperationCode() == null ? "" : row.getOperationCode(), operationCode)) {
                return row;
            }
        }
        return null;
    }

    /** 规则正文不展示内部 ID、版本或业务编码；标题统一为流程/操作规则名称。 */
    private static String renderRules(List<AiProcessKnowledge> rules) {
        StringBuilder text = new StringBuilder();
        for (AiProcessKnowledge rule : rules) {
            if (!text.isEmpty()) {
                text.append("\n\n");
            }
            String name = rule.getName() == null ? "" : rule.getName().strip();
            String heading = name;
            if (!heading.endsWith("规则") && !heading.endsWith("流程")) {
                heading = heading + ("PROCESS".equals(rule.getKnowledgeType()) ? "流程" : "操作规则");
            }
            text.append(heading).append('\n').append(rule.getContent().strip());
        }
        return text.toString();
    }

    private static String operationLabel(String name) {
        if (name == null || name.isBlank()) {
            return "";
        }
        return name.strip().replaceAll("(操作规则|规则|流程)$", "");
    }

    private static int intValue(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    private static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception error) {
            return String.valueOf(text.hashCode());
        }
    }
}
