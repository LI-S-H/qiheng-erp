package com.qiheng.erp.ai.forecast;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mockStatic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import cn.dev33.satoken.stp.StpUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.forecast.algorithm.ForecastAlgorithmRunner;
import com.qiheng.erp.ai.mapper.ForecastMapper;
import com.qiheng.erp.ai.python.sandbox.PythonSandboxRuntime;
import com.qiheng.erp.security.context.UserContext;
import com.qiheng.erp.security.domain.dto.LoginUser;
import java.util.concurrent.TimeUnit;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** 显式启用时，用开发库真实商品及独立沙箱核对预测接口；权限上下文仅在测试线程模拟。 */
@EnabledIfEnvironmentVariable(named = "ERP_FORECAST_DEV_IT", matches = "true")
class ForecastDevIT {
    @Test
    void submitsAndReadsRealForecastTask() throws Exception {
        var source = new UnpooledDataSource("com.mysql.cj.jdbc.Driver", System.getenv("ERP_FORECAST_DEV_URL"),
                System.getenv("ERP_FORECAST_DEV_USER"), System.getenv("ERP_FORECAST_DEV_PASSWORD"));
        var config = new Configuration();
        config.addMapper(ForecastMapper.class);
        config.addMapper(ForecastTaskMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(config);
        var session = new SqlSessionTemplate(factory.getObject());
        var mapper = session.getMapper(ForecastMapper.class);
        var tasks = session.getMapper(ForecastTaskMapper.class);
        var json = new ObjectMapper().findAndRegisterModules();
        try (var runtime = new PythonSandboxRuntime(json, "erp-ai-sandbox:local")) {
            var service = new ForecastService(mapper, new ForecastAlgorithmRunner(json), runtime, json);
            var taskService = new ForecastTaskService(tasks, service, json, runtime);
            var mvc = MockMvcBuilders.standaloneSetup(new ForecastController((ForecastLegacyService) null, taskService)).build();
            var user = new LoginUser();
            user.setUserId(1L);
            String method = System.getenv().getOrDefault("ERP_FORECAST_DEV_METHOD", "MOVING_AVERAGE");
            try (var permissions = mockStatic(StpUtil.class); var context = mockStatic(UserContext.class)) {
                context.when(UserContext::requireCurrentUser).thenReturn(user);
                String payload = json.writeValueAsString(new ForecastModels.TaskRequest(
                        java.util.List.of(new ForecastModels.ObjectRequest(System.getenv("ERP_FORECAST_DEV_PRODUCT"),
                                "SPECIFIC", System.getenv("ERP_FORECAST_DEV_WAREHOUSE"))), method, 7, true));
                var response = mvc.perform(post("/dashboard/forecast/tasks").contentType(MediaType.APPLICATION_JSON).content(payload))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
                var body = json.readTree(response);
                assertThat(body.path("code").asInt()).isZero();
                String taskId = body.path("data").path("tasks").get(0).path("taskId").asText();
                assertThat(taskId).matches("[0-9]+");
                user.setUserId(2L);
                String concurrentResponse = mvc.perform(post("/dashboard/forecast/tasks").contentType(MediaType.APPLICATION_JSON).content(payload))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
                assertThat(json.readTree(concurrentResponse).path("data").path("tasks").get(0).path("taskId").asText()).isEqualTo(taskId);
                user.setUserId(1L);
                var until = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
                while (System.nanoTime() < until) {
                    String content = mvc.perform(get("/dashboard/forecast/tasks/{taskId}", taskId))
                            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
                    var task = json.readTree(content).path("data");
                    String state = task.path("status").asText();
                    if ("COMPLETED".equals(state)) {
                        var item = task.path("result").path("objects").get(0);
                        assertThat(item.path("forecast").size()).isEqualTo(7);
                        assertThat(item.path("backtest").path("status").asText()).isNotBlank();
                        assertThat(item.path("productId").asText()).isEqualTo(System.getenv("ERP_FORECAST_DEV_PRODUCT"));
                        String normalPayload = json.writeValueAsString(new ForecastModels.TaskRequest(
                                java.util.List.of(new ForecastModels.ObjectRequest(System.getenv("ERP_FORECAST_DEV_PRODUCT"),
                                        "SPECIFIC", System.getenv("ERP_FORECAST_DEV_WAREHOUSE"))), method, 7, false));
                        String cachedResponse = mvc.perform(post("/dashboard/forecast/tasks").contentType(MediaType.APPLICATION_JSON).content(normalPayload))
                                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
                        assertThat(json.readTree(cachedResponse).path("data").path("tasks").get(0).path("taskId").asText()).isEqualTo(taskId);
                        return;
                    }
                    assertThat(state).as("任务失败: " + task.path("message").asText()).isIn("PENDING", "RUNNING");
                    Thread.sleep(1000);
                }
                throw new AssertionError("真实预测任务在 90 秒内未完成");
            } finally {
                taskService.shutdown();
            }
        }
    }
}
