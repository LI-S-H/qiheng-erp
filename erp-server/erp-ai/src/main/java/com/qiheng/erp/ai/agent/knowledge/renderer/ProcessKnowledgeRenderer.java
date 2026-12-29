package com.qiheng.erp.ai.agent.knowledge.renderer;

import com.qiheng.erp.ai.capability.knowledge.common.model.KnowledgeOmissionHint;
import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessKnowledge;
import com.qiheng.erp.ai.shared.text.TokenEstimator;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 操作流程知识 System Message 渲染器。
 *
 * <p>按方案第十一节模板渲染完整流程/操作正文，不带内部 ID、版本、业务编码或评分；
 * 正常预算 10000 Token、最后一条宽限 2000 Token（硬上限 12000）；超预算知识整块省略，
 * 通过补读提示列出 ID 与名称，不截断、不压缩正文。</p>
 */
public final class ProcessKnowledgeRenderer {

    private static final String HEADER = """
            【ERP 操作流程知识】

            以下内容为当前 ERP 系统已配置的业务流程及操作规则。

            涉及具体业务操作时，请根据对应流程、状态转换条件和
            操作限制进行处理。

            用户当前单据状态、操作权限、库存数量等实时信息，
            必须通过实际业务数据及工具结果确认。

            不得仅根据流程知识推断某张单据当前已经满足执行条件。
            不得将尚未执行的操作描述为已经完成。""";

    private static final String HINT_OUTRO = """
            如需查看，请调用 search_process_knowledge 工具，输入上述对应 ID。
            如需检索其他操作流程知识，也可调用 search_process_knowledge 工具。""";

    private static final String SHORT_HINT = "【操作流程知识】相关流程知识因上下文预算限制暂未展示，"
            + "如需使用请调用 search_process_knowledge 工具。";

    private ProcessKnowledgeRenderer() {
    }

    /**
     * 渲染结果及预算使用情况。
     *
     * @param text         最终 System 追加文本
     * @param tokens       估算 Token
     * @param includedIds  实际展示正文的知识 ID
     * @param omittedIds   未展示正文的知识 ID（含省略与补读提示）
     * @param overflowUsed 是否使用最后一条宽限
     */
    public record Rendered(String text, int tokens, List<Long> includedIds, List<Long> omittedIds,
                           boolean overflowUsed, List<Long> listedHintIds) {
        public Rendered {
            text = text == null ? "" : text;
            includedIds = includedIds == null ? List.of() : List.copyOf(includedIds);
            omittedIds = omittedIds == null ? List.of() : List.copyOf(omittedIds);
            listedHintIds = listedHintIds == null ? List.of() : List.copyOf(listedHintIds);
        }

        public static Rendered empty() {
            return new Rendered("", 0, List.of(), List.of(), false, List.of());
        }
    }

    public static Rendered render(List<ProcessKnowledge> orderedKnowledge, int softBudget, int overflowTokens,
                                  List<String> notices) {
        return render(orderedKnowledge, softBudget, overflowTokens, -1, notices, List.of());
    }

    public static Rendered render(List<ProcessKnowledge> orderedKnowledge, int softBudget, int overflowTokens,
                                  int availableTokens, List<String> notices,
                                  List<KnowledgeOmissionHint> promptHints) {
        if (softBudget < 1) {
            throw new IllegalArgumentException("软预算必须大于零");
        }
        if (overflowTokens < 0) {
            throw new IllegalArgumentException("宽限额度不能为负");
        }
        int effectiveSoft = availableTokens < 0 ? softBudget : Math.min(softBudget, availableTokens);
        int hardLimit = availableTokens < 0 ? safeAdd(softBudget, overflowTokens)
                : Math.min(safeAdd(softBudget, overflowTokens), availableTokens);
        if (hardLimit < 1) {
            return Rendered.empty();
        }
        List<ProcessKnowledge> knowledge = orderedKnowledge == null ? List.of() : orderedKnowledge;
        List<KnowledgeOmissionHint> hints = cleanHints(promptHints);
        List<String> effectiveNotices = cleanNotices(notices);
        if (knowledge.isEmpty() && hints.isEmpty()) {
            return renderNoticesOnly(effectiveNotices, hardLimit);
        }
        List<ProcessKnowledge> included = new ArrayList<>();
        List<ProcessKnowledge> omitted = new ArrayList<>();
        boolean overflowUsed = false;
        boolean acceptedOverflow = false;
        for (int index = 0; index < knowledge.size(); index++) {
            ProcessKnowledge item = knowledge.get(index);
            List<ProcessKnowledge> remainingAfter = knowledge.subList(index + 1, knowledge.size());
            if (acceptedOverflow) {
                omitted.add(item);
                omitted.addAll(remainingAfter);
                break;
            }
            List<ProcessKnowledge> trialIncluded = new ArrayList<>(included);
            trialIncluded.add(item);
            int trialTokens = TokenEstimator.estimate(compose(HEADER, trialIncluded, remainingAfter,
                    effectiveNotices, hints, false));
            if (trialTokens <= effectiveSoft) {
                included.add(item);
                continue;
            }
            if (trialTokens <= hardLimit) {
                included.add(item);
                overflowUsed = true;
                acceptedOverflow = true;
                omitted.addAll(remainingAfter);
                break;
            }
            // 单条过大无法放入时继续尝试后续更短的候选（方案 4.3）。
            omitted.add(item);
        }
        String finalText = compose(HEADER, included, omitted, effectiveNotices, hints, false);
        int finalTokens = TokenEstimator.estimate(finalText);
        while (finalTokens > hardLimit && !included.isEmpty()) {
            ProcessKnowledge removed = included.removeLast();
            omitted.add(0, removed);
            finalText = compose(HEADER, included, omitted, effectiveNotices, hints, false);
            finalTokens = TokenEstimator.estimate(finalText);
        }
        if (finalTokens > hardLimit) {
            return renderFallback(omitted, hints, effectiveNotices, hardLimit);
        }
        overflowUsed = overflowUsed || finalTokens > effectiveSoft;
        Set<Long> omittedIds = new LinkedHashSet<>();
        for (ProcessKnowledge item : omitted) {
            omittedIds.add(item.id());
        }
        for (KnowledgeOmissionHint hint : hints) {
            omittedIds.add(hint.id());
        }
        return new Rendered(finalText, finalTokens, included.stream().map(ProcessKnowledge::id).toList(),
                List.copyOf(omittedIds), overflowUsed, hints.stream().map(KnowledgeOmissionHint::id).toList());
    }

    private static Rendered renderNoticesOnly(List<String> notices, int hardLimit) {
        if (notices.isEmpty()) {
            return Rendered.empty();
        }
        String text = composeNotices(notices);
        int tokens = TokenEstimator.estimate(text);
        if (tokens <= hardLimit) {
            return new Rendered(text, tokens, List.of(), List.of(), false, List.of());
        }
        for (String notice : notices) {
            String single = composeNotices(List.of(notice));
            int singleTokens = TokenEstimator.estimate(single);
            if (singleTokens <= hardLimit) {
                return new Rendered(single, singleTokens, List.of(), List.of(), false, List.of());
            }
        }
        return Rendered.empty();
    }

    private static Rendered renderFallback(List<ProcessKnowledge> omitted, List<KnowledgeOmissionHint> hints,
                                           List<String> notices, int hardLimit) {
        if (!omitted.isEmpty() || !hints.isEmpty()) {
            List<String> candidates = new ArrayList<>();
            candidates.add(compose(HEADER, List.of(), omitted, notices, hints, true));
            candidates.add(compactHint(omitted, hints));
            candidates.add(SHORT_HINT);
            for (int index = 0; index < candidates.size(); index++) {
                String candidate = candidates.get(index);
                int tokens = TokenEstimator.estimate(candidate);
                if (tokens <= hardLimit) {
                    Set<Long> ids = new LinkedHashSet<>();
                    for (ProcessKnowledge item : omitted) {
                        ids.add(item.id());
                    }
                    List<Long> listed = new ArrayList<>();
                    if (index < 2) {
                        for (KnowledgeOmissionHint hint : hints) {
                            ids.add(hint.id());
                            listed.add(hint.id());
                        }
                    }
                    return new Rendered(candidate, tokens, List.of(), List.copyOf(ids), false, listed);
                }
            }
        }
        return renderNoticesOnly(notices, hardLimit);
    }

    private static String compose(String header, List<ProcessKnowledge> included, List<ProcessKnowledge> omitted,
                                  List<String> notices, List<KnowledgeOmissionHint> promptHints, boolean compact) {
        StringBuilder text = new StringBuilder();
        if (!included.isEmpty()) {
            text.append(header);
            int index = 1;
            for (ProcessKnowledge item : included) {
                text.append("\n\n").append(chineseIndex(index++)).append("、").append(singleLine(item.name()))
                        .append("\n\n").append(item.content().strip());
            }
        }
        boolean hasOmitted = !omitted.isEmpty() || !promptHints.isEmpty();
        if (hasOmitted) {
            if (compact) {
                text.append(text.isEmpty() ? "" : "\n\n").append(compactHint(omitted, promptHints));
            } else {
                if (!text.isEmpty()) {
                    text.append("\n\n");
                }
                text.append(renderHints(omitted, promptHints));
            }
        }
        if (!notices.isEmpty()) {
            if (!text.isEmpty()) {
                text.append("\n\n");
            }
            text.append(composeNotices(notices));
        }
        return text.toString();
    }

    private static String renderHints(List<ProcessKnowledge> omitted, List<KnowledgeOmissionHint> promptHints) {
        List<String> freshLines = new ArrayList<>();
        List<String> updatedLines = new ArrayList<>();
        for (ProcessKnowledge item : omitted) {
            freshLines.add("ID " + item.id() + "：" + singleLine(item.name()));
        }
        for (KnowledgeOmissionHint hint : promptHints) {
            String line = "ID " + hint.id() + "：" + singleLine(hint.name());
            if (hint.updated()) {
                updatedLines.add(line);
            } else {
                freshLines.add(line);
            }
        }
        StringBuilder text = new StringBuilder("【本轮未注入的操作流程知识】\n\n");
        if (!updatedLines.isEmpty()) {
            text.append("以下操作规则已更新，但由于上下文预算达到上限，\n未能提供完整正文。\n\n");
            text.append(String.join("\n", updatedLines)).append("\n\n");
        }
        if (!freshLines.isEmpty()) {
            text.append("以下知识已检索到，由于操作流程知识上下文\n达到上限，未提供完整正文。\n\n");
            text.append(String.join("\n", freshLines)).append("\n\n");
        }
        text.append(HINT_OUTRO);
        return text.toString();
    }

    private static String compactHint(List<ProcessKnowledge> omitted, List<KnowledgeOmissionHint> points) {
        StringBuilder text = new StringBuilder("【操作流程知识补充提示】\n未展示 ID：");
        boolean first = true;
        for (ProcessKnowledge item : omitted) {
            if (!first) {
                text.append('、');
            }
            text.append(item.id());
            first = false;
        }
        for (KnowledgeOmissionHint hint : points) {
            if (!first) {
                text.append('、');
            }
            text.append(hint.id());
            first = false;
        }
        text.append("。请调用 search_process_knowledge 工具并输入对应 ID。");
        return text.toString();
    }

    private static String composeNotices(List<String> notices) {
        if (notices.size() == 1 && "本轮未新增操作流程知识。".equals(notices.getFirst())) {
            return "【操作流程知识提示】本轮未新增操作流程知识。";
        }
        StringBuilder text = new StringBuilder("【操作流程知识提示】\n");
        for (int index = 0; index < notices.size(); index++) {
            if (index > 0) {
                text.append('\n');
            }
            text.append("- ").append(singleLine(notices.get(index)));
        }
        return text.toString();
    }

    private static List<String> cleanNotices(List<String> notices) {
        if (notices == null) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (String notice : notices) {
            if (notice != null && !notice.isBlank()) {
                result.add(notice.strip());
            }
        }
        return List.copyOf(result);
    }

    private static List<KnowledgeOmissionHint> cleanHints(List<KnowledgeOmissionHint> hints) {
        if (hints == null || hints.isEmpty()) {
            return List.of();
        }
        List<KnowledgeOmissionHint> result = new ArrayList<>();
        for (KnowledgeOmissionHint hint : hints) {
            if (hint != null && hint.id() > 0) {
                result.add(hint);
            }
        }
        return List.copyOf(result);
    }

    private static String singleLine(String value) {
        return value == null ? "" : value.replaceAll("\\s+", " ").strip();
    }

    private static String chineseIndex(int index) {
        String[] digits = {"零", "一", "二", "三", "四", "五", "六", "七", "八", "九", "十"};
        if (index >= 1 && index <= 10) {
            return digits[index];
        }
        if (index < 20) {
            return "十" + digits[index - 10];
        }
        if (index < 100) {
            int tens = index / 10;
            int ones = index % 10;
            return digits[tens] + "十" + (ones == 0 ? "" : digits[ones]);
        }
        return String.valueOf(index);
    }

    private static int safeAdd(int left, int right) {
        long sum = (long) left + right;
        return sum > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) sum;
    }
}
