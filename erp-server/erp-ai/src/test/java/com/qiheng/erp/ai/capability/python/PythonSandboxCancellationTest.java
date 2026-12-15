package com.qiheng.erp.ai.capability.python;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.runtime.sandbox.box.BaseSandbox;
import io.agentscope.runtime.sandbox.manager.model.container.ContainerModel;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.net.InetSocketAddress;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PythonSandboxCancellationTest {
    @Test
    void cancelledInitializationCleansContainerAfterLateCreation() throws Exception {
        var sandbox = mock(BaseSandbox.class);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var result = new AtomicReference<Throwable>();
        var info = new ContainerModel();
        info.setContainerId("late-container");
        when(sandbox.getInfo()).thenAnswer(invocation -> {
            entered.countDown();
            // 模拟 SDK 创建容器时不响应中断，之后才返回容器信息。
            while (release.getCount() > 0) {
                try { release.await(); } catch (InterruptedException ignored) { }
            }
            return info;
        });
        var session = new PythonSandboxSession(sandbox, new PythonExecutionProtocol(new ObjectMapper()),
                new ObjectMapper(), unused -> { });
        var worker = new Thread(() -> {
            try { session.execute("print(1)", 10, 100); } catch (Throwable error) { result.set(error); }
        });
        worker.start();
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        session.cancel();
        verify(sandbox, never()).close();
        release.countDown();
        worker.join(3000);
        assertFalse(worker.isAlive());
        assertNotNull(result.get());
        verify(sandbox, times(1)).close();
    }

    @Test
    void cancelledTaskCannotOpenSessionEvenBeforeSandboxCreation() {
        try (var runtime = new PythonSandboxRuntime(new ObjectMapper(), "unused")) {
            runtime.registerCancellableTask("cancelled-before-open");
            runtime.cancelTask("cancelled-before-open");
            assertThrows(IllegalStateException.class, () -> runtime.openSession("cancelled-before-open"));
            runtime.finishTask("cancelled-before-open");
            runtime.cancelTask("cancelled-before-open");
            runtime.registerCancellableTask("cancelled-before-open");
            runtime.cancelTask("cancelled-before-open");
            assertThrows(IllegalStateException.class, () -> runtime.openSession("cancelled-before-open"));
            runtime.finishTask("cancelled-before-open");
        }
    }

    @Test
    void cancellationDuringHealthCheckStopsWorkerAndClosesOnce() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        server.createContext("/healthz", exchange -> {
            entered.countDown();
            try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            exchange.close();
        });
        server.start();
        try {
            var sandbox = mock(BaseSandbox.class);
            var info = new ContainerModel();
            info.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
            info.setAuthToken("test");
            info.setSessionId("test");
            when(sandbox.getInfo()).thenReturn(info);
            var session = new PythonSandboxSession(sandbox, new PythonExecutionProtocol(new ObjectMapper()),
                    new ObjectMapper(), unused -> { });
            var worker = new Thread(() -> {
                try { session.execute("print(1)", 10, 100); } catch (RuntimeException ignored) { }
            });
            worker.start();
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            session.cancel();
            session.cancel();
            worker.join(3000);
            assertFalse(worker.isAlive());
            verify(sandbox, timeout(3000).times(1)).close();
            session.close();
            verify(sandbox, times(1)).close();
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    @Test
    void cancellationDuringFailedContainerRegistrationStillClosesContainer() throws Exception {
        var sandbox = mock(BaseSandbox.class);
        var info = new ContainerModel();
        info.setContainerId("created-container");
        when(sandbox.getInfo()).thenReturn(info);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var session = new PythonSandboxSession(sandbox, new PythonExecutionProtocol(new ObjectMapper()),
                new ObjectMapper(), unused -> { }, id -> {
                    entered.countDown();
                    try { release.await(); } catch (InterruptedException ignored) { }
                    throw new IllegalStateException("registration failed");
                });
        var worker = new Thread(() -> {
            try { session.execute("print(1)", 10, 100); } catch (RuntimeException ignored) { }
        });
        worker.start();
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        session.cancel();
        release.countDown();
        worker.join(3000);
        assertFalse(worker.isAlive());
        verify(sandbox, timeout(3000).times(1)).close();
    }
}
