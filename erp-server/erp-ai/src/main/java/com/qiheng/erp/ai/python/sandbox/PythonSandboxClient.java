package com.qiheng.erp.ai.python.sandbox;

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
        return run(code, DEFAULT_TIMEOUT_SECONDS);
    }

    /**
     * 执行包装后的代码；传输层按执行超时加余量设置硬 deadline。
     *
     * <p>HttpClient 的请求超时只覆盖到响应开始，响应体流式不结束时不会触发，
     * 因此用 Future 超时兜底。超时后销毁容器，避免后续调用复用挂死的会话。</p>
     *
     * @param code 包装后的完整代码
     * @param timeoutSeconds Python 子进程执行超时
     * @return 沙箱原始响应
     */
    String run(String code, int timeoutSeconds) {
        try {
            if (connection == null) {
                connection = sandbox.getInfo();
                containerCreated = true;
                try {
                    onCreated.accept(connection.getContainerId());
                    afterInitialization.run();
                    awaitHealthy();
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
                response = http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                        .orTimeout(Math.max(timeoutSeconds, 1) + TRANSFER_GRACE_SECONDS, TimeUnit.SECONDS)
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
    private void awaitHealthy() throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(120).toNanos();
        while (System.nanoTime() < deadline) {
            try {
                var response = http.send(request("/healthz").GET().build(), HttpResponse.BodyHandlers.discarding());
                if (response.statusCode() == 200) {
                    return;
                }
            } catch (IOException ignored) {
                // 沙箱服务启动期间端口可能尚未就绪，稍后重试。
            }
            Thread.sleep(250);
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
