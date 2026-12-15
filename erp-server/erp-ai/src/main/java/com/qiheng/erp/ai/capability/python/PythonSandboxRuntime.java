package com.qiheng.erp.ai.capability.python;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.runtime.sandbox.box.BaseSandbox;
import io.agentscope.runtime.sandbox.manager.ManagerConfig;
import io.agentscope.runtime.sandbox.manager.SandboxService;
import io.agentscope.runtime.sandbox.manager.client.container.docker.DockerClientStarter;
import io.agentscope.runtime.sandbox.manager.model.sandbox.SandboxConfig;
import io.agentscope.runtime.sandbox.manager.registry.SandboxRegistryService;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.LoggerFactory;

/**
 * 按需启动沙箱管理器，并为每个分析任务创建独立沙箱。
 *
 * @author Li
 * @since 2026-11-10
 */
@Component
public final class PythonSandboxRuntime implements AutoCloseable {
    private final ObjectMapper mapper;
    private final String image;
    private final String sandboxNetwork;
    private final Set<PythonSandboxSession> sessions = new HashSet<>();
    private final Map<String, CancellableTask> cancellableTasks = new ConcurrentHashMap<>();
    private SandboxService service;
    private boolean closed;
    private SandboxRetention retention;

    private static final class CancellableTask {
        private boolean cancelled;
        private Thread worker;
        private PythonSandboxSession session;
    }

    /** 在任务入队前登记，以便排队期间也可以响应超时。 */
    public void registerCancellableTask(String taskId) {
        if (taskId == null || taskId.isBlank() || cancellableTasks.putIfAbsent(taskId, new CancellableTask()) != null) {
            throw new IllegalArgumentException("Python 沙箱任务登记无效或重复");
        }
    }

    /** 非阻塞请求取消；尚未创建完毕的容器将在创建返回后清理。 */
    public void cancelTask(String taskId) {
        CancellableTask task = cancellableTasks.get(taskId);
        if (task == null) {
            return;
        }
        synchronized (task) {
            task.cancelled = true;
            if (task.worker != null && task.worker != Thread.currentThread()) {
                task.worker.interrupt();
            }
            if (task.session != null) {
                task.session.cancel();
            }
        }
    }

    /** 注入单实例沙箱登记；测试中可使用未启用登记的独立运行时。 */
    @Autowired
    public void setRetention(SandboxRetention retention) {
        this.retention = retention;
    }

    public void startTask(String taskId) {
        CancellableTask task = cancellableTasks.get(taskId);
        if (task != null) {
            synchronized (task) {
                if (task.cancelled) {
                    throw new IllegalStateException("Python 沙箱任务已取消");
                }
                task.worker = Thread.currentThread();
            }
        }
        if (retention != null) {
            retention.start(taskId);
        }
    }

    public void touchTask(String taskId) {
        if (retention != null) {
            try {
                retention.touch(taskId);
            } catch (RuntimeException error) {
                LoggerFactory.getLogger(PythonSandboxRuntime.class)
                        .warn("更新沙箱活动时间失败 taskId={}", taskId, error);
            }
        }
    }

    public void finishTask(String taskId) {
        CancellableTask task = cancellableTasks.get(taskId);
        if (task != null) {
            synchronized (task) {
                task.worker = null;
                task.session = null;
                cancellableTasks.remove(taskId, task);
            }
        }
        if (retention != null) {
            try {
                retention.finish(taskId);
            } catch (RuntimeException error) {
                LoggerFactory.getLogger(PythonSandboxRuntime.class)
                        .warn("沙箱登记清理失败 taskId={}", taskId, error);
            }
        }
    }

    /** 配置任务沙箱使用的镜像及 JSON 序列化器。 */
    public PythonSandboxRuntime(ObjectMapper mapper, String image) {
        this(mapper, image, "");
    }

    @Autowired
    public PythonSandboxRuntime(ObjectMapper mapper,
            @Value("${erp.ai.python.sandbox-image:erp-ai-sandbox:local}") String image,
            @Value("${ERP_AI_SANDBOX_NETWORK:}") String sandboxNetwork) {
        this.mapper = mapper;
        this.image = image;
        this.sandboxNetwork = sandboxNetwork;
    }

    /** 打开任务会话；容器由框架在首次执行时创建。 */
    public synchronized PythonSandboxSession openSession() {
        return openSession(null);
    }

    /** 任务上下文传入任务 ID，以便登记实际创建的容器。 */
    public synchronized PythonSandboxSession openSession(String taskId) {
        if (closed) {
            throw new IllegalStateException("Python 沙箱管理器已关闭");
        }
        CancellableTask task = taskId == null ? null : cancellableTasks.get(taskId);
        if (task != null) {
            synchronized (task) {
                if (task.cancelled) {
                    throw new IllegalStateException("Python 沙箱任务已取消");
                }
            }
        }
        if (service == null) {
            // 首个任务初始化管理服务；之后的任务复用服务，但分别创建沙箱。
            var config = new SandboxConfig.Builder()
                    .imageName(image)
                    .sandboxType("base")
                    .securityLevel("high")
                    .timeout(120)
                    .description("ERP Python 分析沙箱")
                    .runtimeConfig(Map.of(
                            "mem_limit", "512m",
                            "nano_cpus", 1_000_000_000L,
                            "privileged", false
                    ))
                    .build();
            SandboxRegistryService.register(BaseSandbox.class, config);
            var manager = ManagerConfig.builder()
                    .containerPrefixKey("erp-ai-python")
                    .clientStarter(sandboxNetwork.isBlank()
                            ? DockerClientStarter.builder().build()
                            : new IsolatedDockerClientStarter(sandboxNetwork))
                    .build();
            var started = new SandboxService(manager);
            started.start();
            service = started;
        }
        var sandbox = new BaseSandbox(service, "erp-ai-python", UUID.randomUUID().toString());
        var session = new PythonSandboxSession(sandbox, new PythonExecutionProtocol(mapper), mapper, this::forget,
                id -> { if (retention != null && taskId != null) { retention.register(taskId, id); } });
        sessions.add(session);
        if (task != null) {
            synchronized (task) {
                if (task.cancelled) {
                    session.close();
                    throw new IllegalStateException("Python 沙箱任务已取消");
                }
                task.session = session;
            }
        }
        return session;
    }

    /** 会话结束后移除引用，避免管理器持有已释放的任务。 */
    private synchronized void forget(PythonSandboxSession session) {
        sessions.remove(session);
    }

    /** 只关闭本实例创建的任务，不调用跨实例的全局清理。 */
    @Override
    @PreDestroy
    public void close() {
        Set<PythonSandboxSession> toClose;
        SandboxService toStop;
        synchronized (this) {
            closed = true;
            toClose = Set.copyOf(sessions);
            toStop = service;
            service = null;
        }
        for (PythonSandboxSession session : toClose) {
            session.close();
        }
        if (toStop != null) {
            toStop.close();
        }
    }
}
