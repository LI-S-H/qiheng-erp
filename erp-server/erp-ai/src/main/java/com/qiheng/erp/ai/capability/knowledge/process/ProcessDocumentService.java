package com.qiheng.erp.ai.capability.knowledge.process;

import com.qiheng.erp.ai.capability.knowledge.process.index.ProcessIndexService;
import com.qiheng.erp.ai.capability.knowledge.process.index.ProcessReconcileReport;
import com.qiheng.erp.ai.capability.knowledge.process.index.ProcessSyncReport;
import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessDocumentInput;
import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessImportResult;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiProcessKnowledge;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiProcessKnowledgeMapper;
import com.qiheng.erp.search.domain.MarkdownStructureParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * 操作流程知识文档导入、版本更新、启停用、删除和同步重试入口；启动不自动扫描目录或导入数据。
 */
public final class ProcessDocumentService {

    private static final Logger log = LoggerFactory.getLogger(ProcessDocumentService.class);
    private static final Pattern CODE = Pattern.compile("^[A-Z][A-Z0-9_]{0,63}$");
    private static final int MAX_NAME = 128;
    private static final int MAX_DESCRIPTION = 4000;
    private static final int MAX_CONTENT = 200_000;

    private final AiProcessKnowledgeProperties properties;
    private final AiProcessKnowledgeMapper mapper;
    private final ProcessIndexService indexService;
    private final MarkdownStructureParser markdown = new MarkdownStructureParser();
    private final ConcurrentHashMap<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    public ProcessDocumentService(AiProcessKnowledgeProperties properties, AiProcessKnowledgeMapper mapper,
                                  ProcessIndexService indexService) {
        this.properties = properties;
        this.mapper = mapper;
        this.indexService = indexService;
    }

    /** 新增或更新一份流程/操作文档；内容与元数据未变化且同步成功时幂等跳过。 */
    public ProcessImportResult importDocument(ProcessDocumentInput input) {
        Question question;
        try {
            question = validate(input);
        } catch (IllegalArgumentException error) {
            return new ProcessImportResult(null, input == null ? null : input.knowledgeType(),
                    input == null ? null : input.processCode(), input == null ? null : input.operationCode(),
                    null, false, false, error.getMessage(), null);
        }
        String lockKey = question.knowledgeType() + ":" + question.processCode() + ":" + question.operationCode();
        long started = System.nanoTime();
        return withLock(lockKey, () -> {
            try {
                AiProcessKnowledge existing = mapper.selectByBusinessKey(question.knowledgeType(),
                        question.processCode(), question.operationCode());
                if (existing != null && sameContent(existing, question) && existing.getStatus() != null
                        && existing.getStatus() == 1 && "SUCCESS".equals(existing.getSyncStatus())) {
                    return new ProcessImportResult(existing.getId(), existing.getKnowledgeType(),
                            existing.getProcessCode(), existing.getOperationCode(), existing.getVersion(), true,
                            true, null, ProcessSyncReport.skipped("import", existing.getId(),
                            existing.getProcessCode(), existing.getOperationCode(), existing.getVersion(),
                            elapsed(started)));
                }
                long id;
                int version;
                if (existing == null) {
                    AiProcessKnowledge document = new AiProcessKnowledge()
                            .setKnowledgeType(question.knowledgeType())
                            .setProcessCode(question.processCode())
                            .setOperationCode(question.operationCode())
                            .setName(question.name())
                            .setAliases(question.aliases())
                            .setDescription(question.description())
                            .setContent(question.content())
                            .setStatus(1);
                    mapper.insertDocument(document);
                    if (document.getId() == null) {
                        throw new IllegalStateException("创建流程知识未返回主键");
                    }
                    id = document.getId();
                    version = 1;
                } else {
                    id = existing.getId();
                    int expected = existing.getVersion() == null ? 0 : existing.getVersion();
                    int updated = mapper.updateContentAndBumpVersion(id, question.name(), question.aliases(),
                            question.description(), question.content(), 1, expected);
                    if (updated == 0) {
                        return new ProcessImportResult(id, question.knowledgeType(), question.processCode(),
                                question.operationCode(), existing.getVersion(), false, false,
                                "文档版本冲突，未更新", null);
                    }
                    version = expected + 1;
                }
                ProcessSyncReport sync = indexService.syncDocument(id, version);
                return new ProcessImportResult(id, question.knowledgeType(), question.processCode(),
                        question.operationCode(), version, false, sync.success(), sync.error(), sync);
            } catch (RuntimeException error) {
                log.warn("流程知识导入失败 key={} errorType={}", lockKey, error.getClass().getSimpleName());
                return new ProcessImportResult(null, question.knowledgeType(), question.processCode(),
                        question.operationCode(), null, false, false, safeMessage(error), null);
            }
        });
    }

    /** 启用或停用文档；停用会提升版本并在事务后从 ES 删除投影。 */
    public ProcessImportResult setEnabled(long id, boolean enabled) {
        return withLock("id:" + id, () -> {
            AiProcessKnowledge existing = mapper.selectAnyById(id);
            if (existing == null) {
                return new ProcessImportResult(id, null, null, null, null, false, false, "文档不存在：" + id, null);
            }
            int targetStatus = enabled ? 1 : 0;
            if (existing.getStatus() != null && existing.getStatus() == targetStatus
                    && "SUCCESS".equals(existing.getSyncStatus())) {
                return new ProcessImportResult(id, existing.getKnowledgeType(), existing.getProcessCode(),
                        existing.getOperationCode(), existing.getVersion(), true, true, null,
                        ProcessSyncReport.skipped("state", id, existing.getProcessCode(),
                                existing.getOperationCode(), existing.getVersion(), 0));
            }
            int expected = existing.getVersion() == null ? 0 : existing.getVersion();
            int updated = mapper.updateStatusAndBumpVersion(id, targetStatus, expected);
            if (updated == 0) {
                return new ProcessImportResult(id, existing.getKnowledgeType(), existing.getProcessCode(),
                        existing.getOperationCode(), existing.getVersion(), false, false,
                        "文档版本冲突，状态未更新", null);
            }
            int version = expected + 1;
            ProcessSyncReport sync = indexService.syncDocument(id, version);
            return new ProcessImportResult(id, existing.getKnowledgeType(), existing.getProcessCode(),
                    existing.getOperationCode(), version, false, sync.success(), sync.error(), sync);
        });
    }

    /** 逻辑删除：停用并从 ES 移除投影，MySQL 保留可恢复。 */
    public ProcessImportResult deleteDocument(long id) {
        return setEnabled(id, false);
    }

    /** 重试 FAILED 与超时 PENDING 文档；按最新版本同步，旧版本不覆盖新版本。 */
    public List<ProcessSyncReport> retryFailed(int limit) {
        if (limit < 1 || limit > 1000) {
            throw new IllegalArgumentException("重试数量必须在 1-1000 之间");
        }
        LocalDateTime staleBefore = LocalDateTime.now()
                .minusSeconds(properties.sync().pendingTimeoutSeconds());
        List<ProcessSyncReport> reports = new ArrayList<>();
        for (AiProcessKnowledge candidate : mapper.selectRetryCandidates(staleBefore, limit)) {
            if (candidate == null || candidate.getId() == null) {
                continue;
            }
            AiProcessKnowledge current = mapper.selectAnyById(candidate.getId());
            if (current == null || current.getVersion() == null) {
                continue;
            }
            ProcessSyncReport report = indexService.syncDocument(current.getId(), current.getVersion());
            if (report != null) {
                reports.add(report);
            }
        }
        return List.copyOf(reports);
    }

    /** 只读对账全部文档，不写 MySQL 或 ES。 */
    public List<ProcessReconcileReport> reconcileReadOnly() {
        return indexService.reconcileAll();
    }

    /** 显式初始化索引别名。 */
    public ProcessSyncReport initializeIndex() {
        return indexService.initializeAlias();
    }

    /** 显式全量重建到新物理索引并切换别名。 */
    public ProcessSyncReport rebuildIndex() {
        return indexService.rebuildAll();
    }

    /** 清理过期冗余物理索引。 */
    public List<String> cleanupStaleIndices(long protectionMs) {
        return indexService.cleanupStaleIndices(protectionMs);
    }

    private Question validate(ProcessDocumentInput input) {
        if (input == null) {
            throw new IllegalArgumentException("流程知识输入不能为空");
        }
        String type = input.knowledgeType() == null ? "" : input.knowledgeType().trim().toUpperCase();
        if (!"PROCESS".equals(type) && !"OPERATION".equals(type)) {
            throw new IllegalArgumentException("knowledgeType 只能是 PROCESS 或 OPERATION");
        }
        String processCode = input.processCode() == null ? "" : input.processCode().trim();
        if (!CODE.matcher(processCode).matches()) {
            throw new IllegalArgumentException("processCode 必须为大写字母、数字、下划线组成且不超过 64 位");
        }
        String operationCode = input.operationCode() == null ? "" : input.operationCode().trim();
        if ("PROCESS".equals(type)) {
            if (!operationCode.isEmpty()) {
                throw new IllegalArgumentException("PROCESS 文档的 operationCode 必须为空");
            }
        } else if (!CODE.matcher(operationCode).matches()) {
            throw new IllegalArgumentException("OPERATION 文档的 operationCode 必须为大写字母、数字、下划线组成");
        }
        String name = input.name() == null ? "" : input.name().trim();
        if (name.isEmpty() || name.length() > MAX_NAME) {
            throw new IllegalArgumentException("name 不能为空且不超过 " + MAX_NAME + " 字符");
        }
        Set<String> seen = new LinkedHashSet<>();
        List<String> aliases = new ArrayList<>();
        if (input.aliases() != null) {
            for (String alias : input.aliases()) {
                if (alias == null || alias.isBlank()) {
                    throw new IllegalArgumentException("aliases 不能包含空白项");
                }
                String normalized = alias.trim();
                if (normalized.length() > MAX_NAME) {
                    throw new IllegalArgumentException("alias 长度不能超过 " + MAX_NAME + " 字符");
                }
                if (!seen.add(normalized)) {
                    throw new IllegalArgumentException("aliases 不能包含重复项：" + normalized);
                }
                aliases.add(normalized);
            }
        }
        if (aliases.size() > 30) {
            throw new IllegalArgumentException("aliases 最多 30 项");
        }
        String description = input.description() == null ? "" : input.description().trim();
        if (description.isEmpty() || description.length() > MAX_DESCRIPTION) {
            throw new IllegalArgumentException("description 不能为空且不超过 " + MAX_DESCRIPTION + " 字符");
        }
        String content = input.content() == null ? "" : markdown.normalize(input.content()).strip();
        if (content.isEmpty() || content.length() > MAX_CONTENT) {
            throw new IllegalArgumentException("content 不能为空且不超过 " + MAX_CONTENT + " 字符");
        }
        if (!content.startsWith("# ")) {
            throw new IllegalArgumentException("content 必须为以一级标题开头的 Markdown 文档");
        }
        return new Question(type, processCode, operationCode, name, List.copyOf(aliases), description, content);
    }

    private boolean sameContent(AiProcessKnowledge existing, Question question) {
        return Objects.equals(existing.getName(), question.name())
                && Objects.equals(existing.getDescription(), question.description())
                && Objects.equals(existing.getContent(), question.content())
                && Objects.equals(existing.getAliases() == null ? List.of() : existing.getAliases(),
                question.aliases());
    }

    private <T> T withLock(String key, java.util.function.Supplier<T> action) {
        ReentrantLock lock = locks.computeIfAbsent(key, ignored -> new ReentrantLock());
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
            if (!lock.hasQueuedThreads()) {
                locks.remove(key, lock);
            }
        }
    }

    private static long elapsed(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName()
                : message.length() > 900 ? message.substring(0, 900) : message;
    }

    private record Question(String knowledgeType, String processCode, String operationCode, String name,
                            List<String> aliases, String description, String content) {
    }
}
