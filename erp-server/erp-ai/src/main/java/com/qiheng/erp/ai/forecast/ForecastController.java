package com.qiheng.erp.ai.forecast;

import cn.dev33.satoken.stp.StpUtil;
import com.qiheng.erp.common.exception.BizException;
import com.qiheng.erp.common.exception.ErrorCode;
import com.qiheng.erp.common.result.Result;
import com.qiheng.erp.security.context.UserContext;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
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
    private final ForecastService service;
    private final ForecastTaskService taskService;

    @Autowired
    public ForecastController(ForecastService service, ForecastTaskService taskService) {
        this.service = service;
        this.taskService = taskService;
    }

    public ForecastController(ForecastService service) {
        this.service = service;
        this.taskService = null;
    }

    /** 提交预测轮次；相同输入的并发请求共享运行中的任务。 */
    @PostMapping("/tasks")
    public Result<ForecastModels.TaskSubmission> submit(@RequestBody ForecastModels.TaskRequest request) {
        checkPermissions();
        try {
            return Result.ok(taskService.submit(UserContext.requireCurrentUser().getUserId(), request));
        } catch (IllegalArgumentException error) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), error.getMessage());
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
    public Result<ForecastModels.Response> forecast(@RequestBody ForecastModels.Request request) {
        StpUtil.checkPermission("dashboard:overview:query");
        StpUtil.checkPermission("product:query");
        StpUtil.checkPermission("warehouse:query");
        if (request == null || request.objects() == null || request.objects().size() > 3) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "工作台最多比较 3 个预测对象");
        }
        try {
            return Result.ok(service.forecast(UserContext.requireCurrentUser().getUserId(), request));
        } catch (IllegalArgumentException error) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), error.getMessage());
        }
    }

    /** 返回工作台图表所需的最近历史和预测点，复用完整接口的权限与计算。 */
    @PostMapping("/chart")
    public Result<ForecastModels.ChartResponse> chart(@RequestBody ForecastModels.Request request) {
        var response = forecast(request).getData();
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
