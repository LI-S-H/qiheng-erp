package com.qiheng.erp.ai.forecast;

import cn.dev33.satoken.stp.StpUtil;
import com.qiheng.erp.common.exception.BizException;
import com.qiheng.erp.common.exception.ErrorCode;
import com.qiheng.erp.common.result.Result;
import com.qiheng.erp.security.context.UserContext;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.context.request.async.DeferredResult;
import org.springframework.web.context.request.async.DeferredResultProcessingInterceptor;
import org.springframework.web.context.request.async.WebAsyncUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 工作台按当前用户权限发起商品需求预测。 */
@RestController
@RequestMapping("/dashboard/forecast")
public class ForecastController {
    private final ForecastLegacyService service;
    private final ForecastTaskService taskService;
    private final ForecastResultService resultService;
    @Value("${forecast.http-wait-timeout-ms:450000}")
    private long httpWaitTimeoutMillis = 450000;

    @Autowired
    public ForecastController(ForecastLegacyService service, ForecastTaskService taskService,
                              ForecastResultService resultService) {
        this.service = service;
        this.taskService = taskService;
        this.resultService = resultService;
    }

    public ForecastController(ForecastLegacyService service, ForecastTaskService taskService) {
        this.service = service;
        this.taskService = taskService;
        this.resultService = null;
    }

    public ForecastController(ForecastLegacyService service) {
        this.service = service;
        this.taskService = null;
        this.resultService = null;
    }

    /**
     * 工作台提交预测并等待一次结果，最多三个预测项；不再创建或查询持久化批次。
     *
     * <p>等待期间不占用请求线程，HTTP 断开只释放本次等待；共享任务继续执行，用户重试时按指纹复用。</p>
     */
    @PostMapping("/results")
    public CompletableFuture<Result<ForecastResultAssembler.Response>> results(
            @RequestBody ForecastResultService.Request request) {
        checkPermissions();
        if (request == null || request.forecastItems() == null || request.forecastItems().isEmpty()) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "预测项不能为空");
        }
        if (request.forecastItems().size() > 3) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "工作台最多提交 3 个预测项");
        }
        CompletableFuture<ForecastResultAssembler.Response> waiting;
        try {
            waiting = resultService.submitAndWait(UserContext.requireCurrentUser().getUserId(), request);
        } catch (IllegalArgumentException error) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), error.getMessage());
        } catch (ForecastRetryableException error) {
            throw new BizException(ErrorCode.OPERATION_FAILED.getCode(), error.getMessage());
        }
        var response = waiting.thenApply(Result::ok);
        // Servlet 完成/超时只释放本次 HTTP 等待，不取消其他请求共享的计算。
        return waitWithTimeout(response, waiting, response);
    }

    /** 提交预测轮次；相同输入的并发请求共享运行中的任务。 */
    @PostMapping("/tasks")
    public Result<ForecastModels.TaskSubmission> submit(@RequestBody ForecastModels.TaskRequest request) {
        checkPermissions();
        try {
            return Result.ok(taskService.submit(UserContext.requireCurrentUser().getUserId(), request));
        } catch (IllegalArgumentException error) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), error.getMessage());
        } catch (ForecastRetryableException error) {
            throw new BizException(ErrorCode.OPERATION_FAILED.getCode(), error.getMessage());
        }
    }

    /** 每次查询任务均重新检查当前用户的业务权限。 */
    @GetMapping("/tasks/{taskId}")
    public Result<ForecastModels.TaskStatus> task(@PathVariable String taskId) {
        checkPermissions();
        try {
            return Result.ok(taskService.status(taskId));
        } catch (IllegalArgumentException error) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), error.getMessage());
        }
    }

    private void checkPermissions() {
        StpUtil.checkPermission("dashboard:overview:query");
        StpUtil.checkPermission("product:query");
        StpUtil.checkPermission("warehouse:query");
        UserContext.requireCurrentUser();
    }

    /** 工作台一次最多比较三组对象；不限制内部服务未来的批量入口。 */
    @PostMapping
    public CompletableFuture<Result<ForecastModels.Response>> forecast(@RequestBody ForecastModels.Request request) {
        var source = forecastData(request);
        var response = source.thenApply(Result::ok);
        return waitWithTimeout(response, source, response);
    }

    /** 返回工作台图表所需的最近历史和预测点，复用完整接口的权限与计算。 */
    @PostMapping("/chart")
    public CompletableFuture<Result<ForecastModels.ChartResponse>> chart(@RequestBody ForecastModels.Request request) {
        var source = forecastData(request);
        var response = source.thenApply(result -> chartResult(result));
        return waitWithTimeout(response, source, response);
    }

    /** 校验权限与对象数后发起共享预测，异常在这里转换为接口错误码。 */
    private CompletableFuture<ForecastModels.Response> forecastData(ForecastModels.Request request) {
        StpUtil.checkPermission("dashboard:overview:query");
        StpUtil.checkPermission("product:query");
        StpUtil.checkPermission("warehouse:query");
        if (request == null || request.objects() == null || request.objects().size() > 3) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "工作台最多比较 3 个预测对象");
        }
        try {
            return service.forecast(UserContext.requireCurrentUser().getUserId(), request);
        } catch (IllegalArgumentException error) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), error.getMessage());
        } catch (ForecastRetryableException error) {
            throw new BizException(ErrorCode.OPERATION_FAILED.getCode(), error.getMessage());
        }
    }

    /**
     * 为异步响应设置统一的等待上限，并保证断开或超时时释放本次等待。
     *
     * <p>任务截止、等待截止和 HTTP 等待都必须小于反向代理超时；取消只影响本次响应，
     * 已登记的计算任务仍按数据库截止时间收敛。</p>
     */
    private <T> CompletableFuture<T> waitWithTimeout(CompletableFuture<T> future,
                                                     CompletableFuture<?>... cancellables) {
        var attributes = RequestContextHolder.getRequestAttributes();
        if (!(attributes instanceof ServletRequestAttributes servlet) || servlet.getRequest() == null) {
            return future;
        }
        var asyncManager = WebAsyncUtils.getAsyncManager(servlet.getRequest());
        asyncManager.getAsyncWebRequest().setTimeout(httpWaitTimeoutMillis);
        asyncManager.registerDeferredResultInterceptor("forecast-wait", new DeferredResultProcessingInterceptor() {
            @Override
            public <R> void afterCompletion(NativeWebRequest webRequest, DeferredResult<R> result) {
                for (var cancellable : cancellables) {
                    cancellable.cancel(false);
                }
            }
        });
        return future;
    }

    private Result<ForecastModels.ChartResponse> chartResult(ForecastModels.Response response) {
        var start = response.dataCutoff().minusDays(29);
        var objects = response.objects().stream().map(item -> {
            var method = item.methods().isEmpty() ? null : item.methods().getFirst();
            String reason = ForecastModels.chartReason(item, method);
            return new ForecastModels.ChartObject(item.productId(), item.productName(), item.warehouseScope(),
                    item.warehouseId(), item.warehouseName(), item.warehouseStatus(), item.unitName(), item.status(),
                    item.history().stream().filter(point -> !point.date().isBefore(start)).toList(),
                    method == null ? List.of() : method.forecast(), method == null ? null : method.backtest(), reason);
        }).toList();
        return Result.ok(new ForecastModels.ChartResponse(response.status(), response.dataCutoff(), objects));
    }
}