package com.qiheng.erp.ai.capability.python;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.runtime.sandbox.box.BaseSandbox;
import io.agentscope.runtime.sandbox.manager.model.container.ContainerModel;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PythonSandboxClientTest {
    @Test
    void closesContainerWhenCreationIsInterrupted() throws Exception {
        var sandbox = mock(BaseSandbox.class);
        var info = new ContainerModel();
        info.setContainerId("d".repeat(64));
        info.setBaseUrl("http://127.0.0.1:1");
        info.setAuthToken("token");
        info.setSessionId("session");
        var started = new CountDownLatch(1);
        when(sandbox.getInfo()).thenAnswer(invocation -> {
            started.countDown();
            Thread.sleep(500);
            return info;
        });
        var client = new PythonSandboxClient(sandbox, new ObjectMapper());
        try (var executor = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var deadline = System.nanoTime() + java.time.Duration.ofSeconds(5).toNanos();
            var task = executor.submit(() -> client.run("PRIVATE_CODE", 1, deadline));
            assertTrue(started.await(2, java.util.concurrent.TimeUnit.SECONDS));
            task.cancel(true);
        }
        verify(sandbox, timeout(3000)).close();
    }

    @Test
    void healthCheckRespectsCreationDeadline() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/fastapi/healthz", exchange -> {
            try {
                Thread.sleep(5000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            var info = new ContainerModel();
            info.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/fastapi");
            info.setAuthToken("token");
            info.setSessionId("session");
            var sandbox = mock(BaseSandbox.class);
            when(sandbox.getInfo()).thenReturn(info);
            var client = new PythonSandboxClient(sandbox, new ObjectMapper());
            long started = System.nanoTime();
            var deadline = started + java.time.Duration.ofMillis(200).toNanos();
            assertThrows(IllegalStateException.class, () -> client.run("PRIVATE_CODE", 1, deadline));
            long elapsedMillis = (System.nanoTime() - started) / 1_000_000;
            assertTrue(elapsedMillis < 3000, "健康检查没有遵守总截止时间：" + elapsedMillis + "ms");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void closesContainerCreatedAfterCreationDeadline() throws Exception {
        var sandbox = mock(BaseSandbox.class);
        var info = new ContainerModel();
        info.setContainerId("c".repeat(64));
        info.setBaseUrl("http://127.0.0.1:1");
        info.setAuthToken("token");
        info.setSessionId("session");
        when(sandbox.getInfo()).thenAnswer(invocation -> {
            Thread.sleep(300);
            return info;
        });
        var client = new PythonSandboxClient(sandbox, new ObjectMapper());
        var deadline = System.nanoTime() + java.time.Duration.ofMillis(50).toNanos();
        assertThrows(IllegalStateException.class, () -> client.run("PRIVATE_CODE", 1, deadline));
        verify(sandbox, timeout(3000)).close();
    }

    @Test
    void usesSandboxAuthenticationAndDoesNotExposeFailedResponse() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var status = new AtomicInteger(200);
        var authorization = new AtomicReference<String>();
        var session = new AtomicReference<String>();
        server.createContext("/fastapi/healthz", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.createContext("/fastapi/tools/run_ipython_cell", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            session.set(exchange.getRequestHeaders().getFirst("x-agentscope-runtime-session-id"));
            exchange.getRequestBody().readAllBytes();
            byte[] response = (status.get() == 200 ? "{\"isError\":false}" : "PRIVATE_RESPONSE")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status.get(), response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            var info = new ContainerModel();
            info.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/fastapi");
            info.setAuthToken("test-token");
            info.setSessionId("session-id");
            var sandbox = mock(BaseSandbox.class);
            when(sandbox.getInfo()).thenReturn(info);
            var client = new PythonSandboxClient(sandbox, new ObjectMapper());

            assertEquals("{\"isError\":false}", client.run("PRIVATE_CODE"));
            assertEquals("Bearer test-token", authorization.get());
            assertEquals("ssession-id", session.get());
            status.set(403);
            var error = assertThrows(IllegalStateException.class, () -> client.run("PRIVATE_CODE"));
            assertFalse(error.getMessage().contains("PRIVATE_RESPONSE"));
            assertFalse(error.getMessage().contains("PRIVATE_CODE"));
            assertFalse(error.getMessage().contains("test-token"));
            verify(sandbox, times(1)).getInfo();
        } finally {
            server.stop(0);
        }
    }
}
