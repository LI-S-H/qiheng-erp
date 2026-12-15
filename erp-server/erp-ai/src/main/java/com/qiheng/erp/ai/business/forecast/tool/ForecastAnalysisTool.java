package com.qiheng.erp.ai.business.forecast.tool;

import com.alibaba.cloud.ai.graph.agent.tools.ToolContextHelper;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.qiheng.erp.ai.shared.context.AgentToolContext;
import com.qiheng.erp.ai.business.forecast.algorithm.ForecastAlgorithmResult;
import com.qiheng.erp.ai.capability.sql.DataScope;
import com.qiheng.erp.ai.capability.sql.PermissionCodes;
import com.qiheng.erp.common.exception.BizException;
import com.qiheng.erp.common.exception.ErrorCode;
import com.qiheng.erp.security.service.LoginUserService;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import com.qiheng.erp.ai.business.forecast.application.ForecastResultAssembler;
import com.qiheng.erp.ai.business.forecast.application.ForecastResultService;
import com.qiheng.erp.ai.business.forecast.domain.ForecastMethod;
import com.qiheng.erp.ai.business.forecast.domain.ForecastModels;
import com.qiheng.erp.ai.business.forecast.domain.ForecastRetryableException;
/**
 * 分析智能体使用的预测工具，只负责可信身份、参数校验、等待和结果转换。
 *
 * <p>预测算法、历史快照、结果复用和任务登记全部复用现有预测服务；
 * 本工具不直接调用沙箱，也不实现预测计算。</p>
 *
 * @author Li
 * @since 2026-12-09
 */
@Component
public final class ForecastAnalysisTool {
    private static final Logger log = LoggerFactory.getLogger(ForecastAnalysisTool.class);

    private static final String AVAILABLE_METHODS = Arrays.stream(ForecastMethod.values())
            .map(ForecastMethod::code)
            .collect(Collectors.joining("、"));

    private final ForecastResultService results;
    private final LoginUserService users;

    @Value("${forecast.ai-tool-timeout-seconds:300}")
    private long timeoutSeconds = 300;

    @Value("${forecast.ai-tool-max-items:12}")
    private int maxItems = 12;

    public ForecastAnalysisTool(ForecastResultService results, LoginUserService users) {
        this.results = results;
        this.users = users;
    }

    /**
     * 预测系统内商品在指定仓库范围的未来日销量。
     *
     * @param forecastItems 预测项数组，每项包含商品、仓库范围、仓库和算法
     * @param forecastPeriods 预测天数，1 至 90，默认 30
     * @param forceRefresh 是否强制重算，默认 false
     * @param context 服务端注入的可信身份
     * @return 成功时返回逐项预测；工具层失败时返回状态和说明
     */
    @Tool(name = "forecastDemand",
            description = "预测系统内商品在指定仓库范围的未来日销量，由系统预测服务计算并复用已有结果。"
                    + "只在需要系统内商品、仓库的日粒度未来销量时调用；"
                    + "非系统数据、非日粒度、情景模拟或自定义算法改用其他工具。"
                    + "一次最多 12 项，可同时提交多个商品、仓库和算法。"
                    + "返回整体状态、历史截止日和逐项预测；lower/upper 缺失或为 null 表示区间不可用，不是 0。"
                    + "失败时返回 status 和 message，按 message 处理。预测值不等于采购量或补货量。")
    public Map<String, Object> forecastDemand(
            @ToolParam(description = "预测项数组，每项含商品、仓库范围、仓库和方法；最多 12 项")
            List<ForecastItemInput> forecastItems,
            @ToolParam(required = false, description = "预测天数，1 至 90，默认 30")
            Integer forecastPeriods,
            @ToolParam(required = false, description = "是否强制重算，默认 false；相同输入有运行中任务时仍复用")
            Boolean forceRefresh,
            ToolContext context) {
        var identity = ToolContextHelper.getMetadata(context, AgentToolContext.CONTEXT_KEY, AgentToolContext.class)
                .orElseThrow(() -> new IllegalStateException("缺少可信分析任务上下文"));
        boolean allowed;
        try {
            allowed = canForecast(identity.userId());
        } catch (RuntimeException error) {
            log.warn("分析预测权限检查失败 userId={} errorType={}",
                    identity.userId(), error.getClass().getName());
            return failure("SERVICE_FAILED", "预测服务暂时不可用，当前无法完成预测，请向用户说明情况，不要反复重试。");
        }
        if (!allowed) {
            return failure("PERMISSION_DENIED", "当前用户权限不足，无法进行预测。");
        }

        Validated validated;
        try {
            validated = validate(forecastItems, forecastPeriods, forceRefresh);
        } catch (IllegalArgumentException error) {
            return failure("PARAM_ERROR", "预测参数不合法：" + error.getMessage());
        }

        long started = System.nanoTime();
        CompletableFuture<ForecastResultAssembler.Response> waiting;
        try {
            waiting = results.submitAndWait(identity.userId(), new ForecastResultService.Request(
                    validated.items(), validated.periods(), validated.forceRefresh()));
        } catch (ForecastRetryableException error) {
            return failure("BUSY", "预测服务当前繁忙，本次未能受理，请稍后重试。");
        } catch (IllegalArgumentException error) {
            return failure("PARAM_ERROR", "预测参数不合法：" + error.getMessage());
        } catch (BizException error) {
            return failureFor(identity.userId(), validated.items().size(), error);
        } catch (RuntimeException error) {
            log.warn("分析预测登记失败 userId={} items={} errorType={}",
                    identity.userId(), validated.items().size(), error.getClass().getName());
            return failure("SERVICE_FAILED", "预测服务暂时不可用，当前无法完成预测，请向用户说明情况，不要反复重试。");
        }

        try {
            var response = waiting.get(timeoutSeconds, TimeUnit.SECONDS);
            log.info("分析预测完成 userId={} items={} status={} elapsedMs={}",
                    identity.userId(), validated.items().size(), response.status(),
                    (System.nanoTime() - started) / 1_000_000);
            return success(response);
        } catch (TimeoutException error) {
            waiting.cancel(false);
            log.warn("分析预测等待超时 userId={} items={} timeoutSeconds={}",
                    identity.userId(), validated.items().size(), timeoutSeconds);
            return failure("WAIT_TIMEOUT", "本次等待预测结果超时，计算可能仍在继续；请稍后重试，重试会优先复用同一任务。");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            waiting.cancel(false);
            return failure("INTERRUPTED", "本次预测调用被中断，未取得结果；如需继续，请重新发起。");
        } catch (CancellationException error) {
            return failure("INTERRUPTED", "本次预测调用被中断，未取得结果；如需继续，请重新发起。");
        } catch (ExecutionException error) {
            return failureFor(identity.userId(), validated.items().size(), error.getCause());
        }
    }

    /** 支持工作台入口或 AI 分析入口两种现有权限组合。 */
    private boolean canForecast(long userId) {
        var user = users.findByUserId(userId);
        if (user == null) {
            return false;
        }
        var permissions = PermissionCodes.of(user);
        var scope = DataScope.of(permissions);
        // dashboard:overview:query 是多段权限码，DataScope 只按第一段动作识别，需要单独判断。
        boolean workbench = permissions.contains("dashboard:overview:query")
                && scope.modules().containsAll(Set.of("product", "warehouse"));
        boolean aiAnalysis = scope.modules().containsAll(Set.of("product", "warehouse", "sales"));
        return scope.admin() || workbench || aiAnalysis;
    }

    /** 校验并转换模型参数；错误信息直接交给模型修正。 */
    private Validated validate(List<ForecastItemInput> forecastItems, Integer forecastPeriods, Boolean forceRefresh) {
        if (forecastItems == null || forecastItems.isEmpty()) {
            throw new IllegalArgumentException("forecastItems 不能为空");
        }
        if (forecastItems.size() > maxItems) {
            throw new IllegalArgumentException("单次最多 " + maxItems + " 个预测项，请拆分为多次调用");
        }
        int periods = forecastPeriods == null ? 30 : forecastPeriods;
        if (periods < 1 || periods > 90) {
            throw new IllegalArgumentException("forecastPeriods 必须在 1 到 90 之间");
        }
        var items = new ArrayList<ForecastModels.ForecastItem>(forecastItems.size());
        var keys = new HashSet<String>();
        for (var input : forecastItems) {
            if (input == null) {
                throw new IllegalArgumentException("forecastItems 不能包含空项");
            }
            if (input.productId() == null || input.productId().isBlank()) {
                throw new IllegalArgumentException("productId 不能为空");
            }
            String productId = input.productId().trim();
            String warehouseId = input.warehouseId() == null ? null : input.warehouseId().trim();
            if (!"ALL".equals(input.warehouseScope()) && !"SPECIFIC".equals(input.warehouseScope())) {
                throw new IllegalArgumentException("warehouseScope 必须为 ALL 或 SPECIFIC");
            }
            if ("ALL".equals(input.warehouseScope())) {
                if (warehouseId != null && !warehouseId.isEmpty()) {
                    throw new IllegalArgumentException("warehouseScope=ALL 时 warehouseId 必须为空");
                }
                warehouseId = null;
            } else if (warehouseId == null || warehouseId.isEmpty()) {
                throw new IllegalArgumentException("warehouseScope=SPECIFIC 时必须提供 warehouseId");
            }
            if (input.method() == null || !ForecastMethod.codes().contains(input.method())) {
                throw new IllegalArgumentException("算法 " + input.method() + " 不存在。可用算法：" + AVAILABLE_METHODS);
            }
            String key = productId + ":" + input.warehouseScope() + ":"
                    + (warehouseId == null ? "" : warehouseId) + ":" + input.method();
            if (!keys.add(key)) {
                throw new IllegalArgumentException("存在完全相同的预测项，请去重");
            }
            items.add(new ForecastModels.ForecastItem(productId, input.warehouseScope(),
                    warehouseId, input.method()));
        }
        return new Validated(List.copyOf(items), periods, Boolean.TRUE.equals(forceRefresh));
    }

    /** 等待过程中出现的异常按可重试、可修正和服务故障分开返回。 */
    private Map<String, Object> failureFor(long userId, int itemCount, Throwable cause) {
        if (cause instanceof ForecastRetryableException) {
            return failure("BUSY", "预测服务当前繁忙，本次未能受理，请稍后重试。");
        }
        if (cause instanceof IllegalArgumentException) {
            return failure("PARAM_ERROR", "预测参数不合法：" + cause.getMessage());
        }
        if (cause instanceof BizException business && business.getCode() == ErrorCode.PARAM_ERROR.getCode()) {
            return failure("PARAM_ERROR", "预测参数不合法：" + business.getMessage());
        }
        log.warn("分析预测等待失败 userId={} items={} errorType={}",
                userId, itemCount, cause == null ? "null" : cause.getClass().getName());
        return failure("SERVICE_FAILED", "预测服务暂时不可用，当前无法完成预测，请向用户说明情况，不要反复重试。");
    }

    /** 成功或部分成功都保留逐项状态，避免丢弃可用结果。 */
    private Map<String, Object> success(ForecastResultAssembler.Response response) {
        var items = new ArrayList<Map<String, Object>>(response.forecastResults().size());
        for (var entry : response.forecastResults()) {
            items.add(resultItem(entry));
        }
        var result = new LinkedHashMap<String, Object>();
        result.put("status", response.status());
        result.put("dataCutoff", response.dataCutoff() == null ? null : response.dataCutoff().toString());
        if ("FAILED".equals(response.status()) || "TIMEOUT".equals(response.status())) {
            result.put("message", "TIMEOUT".equals(response.status())
                    ? "本次等待预测结果超时，任务可能仍在继续；请稍后重试或按 results 中的 note 说明。"
                    : "预测未成功完成，请按 results 中的 note 说明原因，不要编造数值。");
        }
        result.put("results", items);
        return result;
    }

    /** 一条“商品 + 仓库 + 算法”结果。 */
    private Map<String, Object> resultItem(ForecastResultAssembler.Entry entry) {
        var item = new LinkedHashMap<String, Object>();
        item.put("productId", entry.productId());
        item.put("productName", entry.productName());
        item.put("warehouseScope", entry.warehouseScope());
        item.put("warehouseId", entry.warehouseId());
        item.put("warehouseName", entry.warehouseName());
        item.put("unitName", entry.unitName());
        item.put("method", entry.method());
        item.put("status", entry.status());
        item.put("forecast", entry.forecast().stream().map(this::point).toList());
        item.put("backtest", backtest(entry.backtest()));
        item.put("note", entry.reason());
        return item;
    }

    /** 预测点同时带点值和可空的 95% 近似区间。 */
    private Map<String, Object> point(ForecastModels.Point point) {
        var value = new LinkedHashMap<String, Object>();
        value.put("date", point.date().toString());
        value.put("quantity", point.quantity());
        value.put("lower", point.lower());
        value.put("upper", point.upper());
        return value;
    }

    /** 回测只返回 AI 解释需要的字段；不可用时整个对象为空。 */
    private Map<String, Object> backtest(ForecastAlgorithmResult.Backtest backtest) {
        if (backtest == null) {
            return null;
        }
        var value = new LinkedHashMap<String, Object>();
        value.put("status", backtest.status());
        value.put("horizon", backtest.horizon());
        value.put("sampleCount", backtest.sampleCount());
        value.put("mae", backtest.mae());
        value.put("bias", backtest.bias());
        value.put("reason", backtest.reason());
        return value;
    }

    /** 工具层失败只给状态和说明，不伪造预测结果。 */
    private Map<String, Object> failure(String status, String message) {
        var result = new LinkedHashMap<String, Object>();
        result.put("status", status);
        result.put("message", message);
        return result;
    }

    private record Validated(List<ForecastModels.ForecastItem> items, int periods, boolean forceRefresh) {
    }

    /** 单个预测项；字段说明由框架注入工具参数，不需要在工具描述里重复。 */
    public record ForecastItemInput(
            @JsonProperty(required = true)
            @JsonPropertyDescription("必填：系统内商品 ID")
            String productId,

            @JsonProperty(required = true)
            @JsonPropertyDescription("必填：ALL 表示全部可查询仓库，SPECIFIC 表示指定仓库")
            String warehouseScope,

            @Nullable
            @JsonPropertyDescription("可选：warehouseScope=SPECIFIC 时必填仓库 ID；ALL 时省略")
            String warehouseId,

            @JsonProperty(required = true)
            @JsonPropertyDescription("必填：MOVING_AVERAGE、HOLT、SEASONAL_NAIVE、CROSTON、HOLT_WINTERS、TSB、LIGHTGBM 之一")
            String method) {
    }
}
