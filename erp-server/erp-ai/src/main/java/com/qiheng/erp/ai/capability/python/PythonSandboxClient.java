package com.qiheng.erp.ai.capability.python;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import io.agentscope.runtime.sandbox.box.BaseSandbox;
import io.agentscope.runtime.sandbox.manager.model.container.ContainerModel;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * 调用任务沙箱内的 Python 工具，不记录代码或数据请求正文。
 *
 * @author Li
 * @since 2026-11-10
 */
final class PythonSandboxClient {
    /** 默认执行超时，准备数据等内部调用使用。 */
    static final int DEFAULT_TIMEOUT_SECONDS = 60;

    /** 执行结束后等待结果回传的余量，超过即判定传输已失效。 */
    private static final long TRANSFER_GRACE_SECONDS = 30;

    private final BaseSandbox sandbox;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private volatile ContainerModel connection;
    private volatile boolean containerCreated;
    private final Consumer<String> onCreated;
    private final Runnable afterInitialization;

    /** 绑定单个任务沙箱，并准备 HTTP 请求所需的序列化器。 */
    PythonSandboxClient(BaseSandbox sandbox, ObjectMapper mapper) {
        this(sandbox, mapper, id -> {});
    }

    PythonSandboxClient(BaseSandbox sandbox, ObjectMapper mapper, Consumer<String> onCreated) {
        this(sandbox, mapper, onCreated, () -> {});
    }

    PythonSandboxClient(BaseSandbox sandbox, ObjectMapper mapper, Consumer<String> onCreated,
                        Runnable afterInitialization) {
        this.sandbox = sandbox;
        this.mapper = mapper;
        this.onCreated = onCreated;
        this.afterInitialization = afterInitialization;
    }

    /** 容器信息可用后，取消方才可以尝试关闭容器。 */
    boolean isInitialized() {
        return containerCreated;
    }

    /** 初始化容器后调用 Python 入口，错误信息不包含请求正文或认证信息。 */
    String run(String code) {
        return run(code, DEFAULT_TIMEOUT_SECONDS, 0L);
    }

    /** 执行包装后的代码；传输层按执行超时加余量设置硬 deadline。 */
    String run(String code, int timeoutSeconds) {
        return run(code, timeoutSeconds, 0L);
    }

    /**
     * 执行包装后的代码，并把容器创建和健康检查限制在调用方给出的总截止时间内。
     *
     * <p>容器创建超时后，创建任务可能仍在后台返回；此时必须关闭迟到的容器，
     * 不能让下一次借用误把它当作健康容器。</p>
     *
     * @param code 包装后的完整代码
     * @param timeoutSeconds Python 子进程执行超时
     * @param deadlineNanos 创建/健康检查总截止时间；0 表示沿用默认上限
     * @return 沙箱原始响应
     */
    String run(String code, int timeoutSeconds, long deadlineNanos) {
        try {
            if (connection == null) {
                connection = createContainer(deadlineNanos);
                containerCreated = true;
                try {
                    onCreated.accept(connection.getContainerId());
                    afterInitialization.run();
                    awaitHealthy(deadlineNanos);
                } catch (RuntimeException | InterruptedException error) {
                    try {
                        // 即使登记或健康检查失败，也要处理其间发生的取消。
                        afterInitialization.run();
                    } finally {
                        connection = null;
                    }
                    throw error;
                }
            }
            String body = mapper.writeValueAsString(Map.of("code", code));
            var request = request("/tools/run_ipython_cell")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            HttpResponse<String> response;
            try {
                long waitSeconds = Math.max(timeoutSeconds, 1) + TRANSFER_GRACE_SECONDS;
                if (deadlineNanos > 0) {
                    long remainingSeconds = TimeUnit.NANOSECONDS.toSeconds(deadlineNanos - System.nanoTime());
                    waitSeconds = Math.max(1, Math.min(waitSeconds, remainingSeconds));
                }
                response = http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                        .orTimeout(waitSeconds, TimeUnit.SECONDS)
                        .get();
            } catch (ExecutionException error) {
                if (error.getCause() instanceof TimeoutException) {
                    destroySandbox();
                    throw new IllegalStateException("沙箱执行超时");
                }
                Throwable cause = error.getCause();
                if (cause instanceof IOException io) {
                    throw io;
                }
                throw new IllegalStateException("沙箱调用失败", cause);
            }
            if (response.statusCode() != 200) {
                throw new IllegalStateException("沙箱工具调用失败，HTTP 状态：" + response.statusCode());
            }
            var result = mapper.readTree(response.body());
            if (result == null || result.path("isError").asBoolean(false)) {
                throw new IllegalStateException("沙箱工具返回错误");
            }
            return response.body();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("沙箱调用被中断", error);
        } catch (JsonProcessingException error) {
            // 解析异常可能包含响应原文，不把数据写入异常日志。
            throw new IllegalStateException("沙箱响应格式错误");
        } catch (IOException error) {
            throw new IllegalStateException("沙箱连接失败", error);
        }
    }

    /** 在总截止时间内创建容器；超时的创建结果由回调关闭，不能回填给会话。 */
    private ContainerModel createContainer(long deadlineNanos) throws InterruptedException {
        if (deadlineNanos <= 0) {
            return sandbox.getInfo();
        }
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0) {
            throw new IllegalStateException("沙箱创建超时");
        }
        var creating = CompletableFuture.supplyAsync(sandbox::getInfo);
        try {
            return creating.get(remaining, TimeUnit.NANOSECONDS);
        } catch (TimeoutException error) {
            creating.whenComplete((container, failure) -> closeLateContainer(container));
            throw new IllegalStateException("沙箱创建超时", error);
        } catch (InterruptedException error) {
            // 创建线程被取消/停机中断时，迟到的容器也必须关闭，不能留在池外。
            creating.whenComplete((container, failure) -> closeLateContainer(container));
            Thread.currentThread().interrupt();
            throw error;
        } catch (ExecutionException error) {
            throw new IllegalStateException("沙箱创建失败", error.getCause());
        }
    }

    /** 关闭超时后才返回的容器，避免它绕过池容量继续存活。 */
    private void closeLateContainer(ContainerModel container) {
        if (container == null) {
            return;
        }
        try {
            onCreated.accept(container.getContainerId());
        } catch (RuntimeException error) {
            // 登记失败不影响后面的强制关闭。
        }
        try {
            sandbox.close();
        } catch (RuntimeException error) {
            // 容器可能已被管理器回收。
        }
    }

    /** 超时或通信失败后销毁容器，下一次调用重新创建。 */
    private void destroySandbox() {
        connection = null;
        try {
            sandbox.close();
        } catch (RuntimeException ignored) {
            // 容器可能已不存在，忽略即可。
        }
    }

    /** 容器启动后等待内部服务就绪；只在任务首次执行时调用。 */
    private void awaitHealthy(long deadlineNanos) throws InterruptedException {
        long now = System.nanoTime();
        long defaultDeadline = now + Duration.ofSeconds(120).toNanos();
        long deadline = deadlineNanos <= 0 ? defaultDeadline : Math.min(deadlineNanos, defaultDeadline);
        while (System.nanoTime() < deadline) {
            long remainingNanos = deadline - System.nanoTime();
            if (remainingNanos <= 0) {
                break;
            }
            try {
                var response = http.sendAsync(request("/healthz").GET().build(),
                                HttpResponse.BodyHandlers.discarding())
                        .get(remainingNanos, TimeUnit.NANOSECONDS);
                if (response.statusCode() == 200) {
                    return;
                }
            } catch (TimeoutException error) {
                break;
            } catch (ExecutionException error) {
                // 沙箱服务启动期间端口可能尚未就绪，稍后重试。
            }
            remainingNanos = deadline - System.nanoTime();
            if (remainingNanos <= 0) {
                break;
            }
            Thread.sleep(Math.min(250, Math.max(1, TimeUnit.NANOSECONDS.toMillis(remainingNanos))));
        }
        throw new IllegalStateException("沙箱服务启动超时");
    }

    /** 为当前沙箱构造带认证和会话标识的请求。 */
    private HttpRequest.Builder request(String path) {
        String session = "s" + connection.getSessionId();
        return HttpRequest.newBuilder(URI.create(connection.getBaseUrl() + path))
                .timeout(Duration.ofSeconds(120))
                .header("Authorization", "Bearer " + connection.getAuthToken())
                .header("Content-Type", "application/json")
                .header("x-agentrun-session-id", session)
                .header("x-agentscope-runtime-session-id", session);
    }
}
