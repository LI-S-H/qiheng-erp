package com.qiheng.erp.ai.forecast;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.forecast.algorithm.ForecastAlgorithmResult;
import com.qiheng.erp.ai.forecast.algorithm.ForecastAlgorithmRunner;
import com.qiheng.erp.ai.mapper.ForecastMapper;
import com.qiheng.erp.ai.python.sandbox.PythonSandboxRuntime;
import com.qiheng.erp.ai.python.sandbox.PythonSandboxSession;
import com.qiheng.erp.ai.python.sandbox.PredictionSandboxPool;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import com.qiheng.erp.common.util.IdUtil;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/** 在同一份已确认销售出库序列上计算并复用预测结果。 */
@Service
public class ForecastService {
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    private static final Logger log = LoggerFactory.getLogger(ForecastService.class);
    private static final String DATA_VERSION = "sales-out-confirmed-v1";
    /** Java 侧结果物化版本；区间系数、舍入或点结构变化时必须同步升级。 */
    private static final String MATERIALIZATION_VERSION = "interval-v1";
    private static final Set<String> METHODS = ForecastMethod.codes();
    /** 95% 正态近似区间系数；仅用于展示参考范围，不作为统计保证。 */
    private static final BigDecimal INTERVAL_Z = BigDecimal.valueOf(1.96);
    private final ForecastMapper mapper;
    private final ForecastAlgorithmRunner runner;
    private final PythonSandboxRuntime runtime;
    private final ObjectMapper json;
    private final Clock clock;
    private final PredictionSandboxPool predictionPool;
    private final ForecastLeaseRegistry leases;

    @Autowired
    public ForecastService(ForecastMapper mapper, ForecastAlgorithmRunner runner, PythonSandboxRuntime runtime,
                           ObjectMapper json) {
        this(mapper, runner, runtime, json, Clock.system(BUSINESS_ZONE));
    }

    ForecastService(ForecastMapper mapper, ForecastAlgorithmRunner runner, PythonSandboxRuntime runtime,
                    ObjectMapper json, Clock clock) {
        this.mapper = mapper;
        this.runner = runner;
        this.runtime = runtime;
        this.json = json;
        this.clock = clock;
        this.predictionPool = new PredictionSandboxPool(runtime, 2);
        this.leases = new ForecastLeaseRegistry(predictionPool);
    }

    private record Selection(String productId, long productKey, String scope, String warehouseId, Long warehouseKey) {}
    private record Input(Selection selection, ForecastMapper.ProductRow product, ForecastMapper.WarehouseRow warehouse,
                         List<ForecastModels.Point> history, List<String> limitations, String cacheKey,
                         LocalDate cutoff, List<ForecastMapper.HistoryRow> rows) {}
    private record CacheValue(ForecastAlgorithmResult result, OffsetDateTime calculatedAt) {}
    /** 冻结取数结果，使计算使用的历史与生成标识时一致。 */
    record Snapshot(List<Input> inputs, List<String> methods, int horizon, LocalDate cutoff) {}

    /** 使用服务端用户标识按商品及仓库预测，页面上限由工作台接口单独执行。 */
    public ForecastModels.Response forecast(long userId, ForecastModels.Request request) {
        if (request == null || request.method() == null) {
            throw new IllegalArgumentException("请选择预测对象和算法");
        }
        return forecastMany(userId, request.objects(), List.of(request.method()), request.forecastPeriods());
    }

    /** 多对象和多方法入口供后续业务复用；业务入口负责当前用户权限校验。 */
    public ForecastModels.Response forecastMany(long userId, List<ForecastModels.ObjectRequest> objects,
                                                 List<String> methods, int horizon) {
        return forecastSnapshot(userId, prepareSnapshot(objects, methods, horizon));
    }

    /**
     * 按“商品 + 仓库范围 + 仓库”分组准备快照。
     *
     * <p>同组对象共享一次历史查询，查询窗口取组内算法所需的最大历史；每个“对象 + 算法”在计算指纹
     * 和执行时再分别截取该算法自己的历史，组内互不影响。不同仓库范围不会共用查询条件。</p>
     */
    List<Snapshot> prepareItemSnapshots(List<ForecastModels.ForecastItem> items, int horizon) {
        if (items == null || items.isEmpty() || items.stream().anyMatch(Objects::isNull)
                || items.stream().distinct().count() != items.size()
                || items.stream().anyMatch(item -> item.method() == null)) {
            throw new IllegalArgumentException("预测项不能为空或重复");
        }
        LocalDate cutoff = LocalDate.now(clock.withZone(BUSINESS_ZONE)).minusDays(1);
        var methodsByObject = new LinkedHashMap<ForecastModels.ObjectRequest, List<String>>();
        for (var item : items) {
            methodsByObject.computeIfAbsent(item.object(), key -> new ArrayList<>()).add(item.method());
        }
        var objects = List.copyOf(methodsByObject.keySet());
        var allMethods = methodsByObject.values().stream().flatMap(List::stream).distinct().toList();
        List<Selection> selections = validate(objects, allMethods, horizon);
        Map<ForecastModels.ObjectRequest, Selection> selectionByObject = new HashMap<>();
        for (int index = 0; index < objects.size(); index++) {
            selectionByObject.put(objects.get(index), selections.get(index));
        }
        Map<Long, ForecastMapper.ProductRow> products = loadProducts(selections);
        Map<Long, ForecastMapper.WarehouseRow> warehouses = loadWarehouses(selections);
        Map<ForecastModels.ObjectRequest, Input> inputs = new HashMap<>();
        for (var entry : methodsByObject.entrySet()) {
            Selection selection = selectionByObject.get(entry.getKey());
            int historyDays = historyDays(entry.getValue().stream().distinct().toList(), horizon);
            List<ForecastMapper.HistoryRow> rows = queryHistory(selection, cutoff, historyDays);
            inputs.put(entry.getKey(), prepare(selection, products.get(selection.productKey()),
                    warehouses.get(selection.warehouseKey()), rows, cutoff, historyDays));
        }
        return items.stream().map(item -> new Snapshot(List.of(inputs.get(item.object())),
                List.of(item.method()), horizon, cutoff)).toList();
    }

    Snapshot prepareSnapshot(List<ForecastModels.ObjectRequest> objects, List<String> methods, int horizon) {
        List<Selection> selections = validate(objects, methods, horizon);
        LocalDate cutoff = LocalDate.now(clock.withZone(BUSINESS_ZONE)).minusDays(1);
        int historyDays = historyDays(methods, horizon);
        Map<Long, ForecastMapper.ProductRow> products = loadProducts(selections);
        Map<Long, ForecastMapper.WarehouseRow> warehouses = loadWarehouses(selections);
        List<Input> inputs = new ArrayList<>();
        for (Selection selection : selections) {
            List<ForecastMapper.HistoryRow> rows = queryHistory(selection, cutoff, historyDays);
            inputs.add(prepare(selection, products.get(selection.productKey()),
                    warehouses.get(selection.warehouseKey()), rows, cutoff, historyDays));
        }
        return new Snapshot(List.copyOf(inputs), List.copyOf(methods), horizon, cutoff);
    }

    /** 每个对象单独查询，指定仓库使用精确组合，ALL 不限制仓库。 */
    private List<ForecastMapper.HistoryRow> queryHistory(Selection selection, LocalDate cutoff, int historyDays) {
        LocalDate start = cutoff.minusDays(historyDays - 1L);
        return mapper.history(selection.productKey(), start.atStartOfDay(),
                cutoff.plusDays(1).atStartOfDay(), selection.warehouseKey());
    }

    private Map<Long, ForecastMapper.ProductRow> loadProducts(List<Selection> selections) {
        List<Long> productIds = selections.stream().map(Selection::productKey).distinct().toList();
        Map<Long, ForecastMapper.ProductRow> products = new HashMap<>();
        for (var row : mapper.products(productIds)) {
            products.put(row.id(), row);
        }
        return products;
    }

    private Map<Long, ForecastMapper.WarehouseRow> loadWarehouses(List<Selection> selections) {
        List<Long> warehouseIds = selections.stream().map(Selection::warehouseKey)
                .filter(id -> id != null).distinct().toList();
        Map<Long, ForecastMapper.WarehouseRow> warehouses = new HashMap<>();
        if (!warehouseIds.isEmpty()) {
            for (var row : mapper.warehouses(warehouseIds)) {
                warehouses.put(row.id(), row);
            }
        }
        return warehouses;
    }

    /** 单对象单算法计算标识，不包含用户或刷新轮次；历史无效时不生成标识。 */
    String fingerprint(Snapshot snapshot) {
        if (snapshot.inputs().size() != 1 || snapshot.methods().size() != 1) {
            throw new IllegalArgumentException("计算标识要求单个预测对象及算法");
        }
        Input input = snapshot.inputs().getFirst();
        String method = snapshot.methods().getFirst();
        return input.cacheKey() == null || methodIssue(input, method, snapshot.horizon()) != null
                ? null : cacheKey(input, method, snapshot.horizon());
    }

    /** 结果计算内容不受名称变更影响；展示元数据使用当前名称，原单位和历史保持快照。 */
    ForecastModels.ChartResponse refreshChartMetadata(ForecastModels.ChartResponse response) {
        if (response == null || response.objects().isEmpty()) {
            return response;
        }
        List<Long> products = response.objects().stream()
                .map(item -> IdUtil.parseRequiredLongId(item.productId(), "productId")).distinct().toList();
        List<Long> warehouses = response.objects().stream().map(ForecastModels.ChartObject::warehouseId)
                .filter(id -> id != null && !id.isBlank())
                .map(id -> IdUtil.parseRequiredLongId(id, "warehouseId")).distinct().toList();
        Map<Long, ForecastMapper.ProductRow> productMap = new HashMap<>();
        mapper.products(products).forEach(item -> productMap.put(item.id(), item));
        Map<Long, ForecastMapper.WarehouseRow> warehouseMap = new HashMap<>();
        if (!warehouses.isEmpty()) {
            mapper.warehouses(warehouses).forEach(item -> warehouseMap.put(item.id(), item));
        }
        var objects = response.objects().stream().map(item -> {
            var product = productMap.get(IdUtil.parseRequiredLongId(item.productId(), "productId"));
            var warehouse = item.warehouseId() == null ? null
                    : warehouseMap.get(IdUtil.parseRequiredLongId(item.warehouseId(), "warehouseId"));
            return new ForecastModels.ChartObject(item.productId(), product == null ? item.productName() : product.name(),
                    item.warehouseScope(), item.warehouseId(), warehouse == null ? item.warehouseName() : warehouse.name(),
                    warehouse == null ? item.warehouseStatus() : warehouse.status(), item.unitName(), item.status(),
                    item.history(), item.forecast(), item.backtest(), item.reason());
        }).toList();
        return new ForecastModels.ChartResponse(response.status(), response.dataCutoff(), objects);
    }

    /** 请求结束对应任务的 Python 执行；具体资源清理由运行时负责。 */
    void cancelTask(String taskId) {
        leases.cancel(taskId);
    }

    void registerPooledTask(String taskId) { leases.register(taskId); }

    void finishPooledTask(String taskId) { leases.finish(taskId); }

    @PreDestroy
    public void closePredictionPool() { predictionPool.close(); }

    ForecastModels.Response forecastSnapshot(long userId, Snapshot snapshot) {
        return forecastSnapshot(userId, snapshot, "forecast_" + UUID.randomUUID().toString().replace("-", ""));
    }

    ForecastModels.Response forecastSnapshot(long userId, Snapshot snapshot, String taskId) {
        List<Input> inputs = snapshot.inputs();
        List<String> methods = snapshot.methods();
        int horizon = snapshot.horizon();
        LocalDate cutoff = snapshot.cutoff();
        List<ForecastModels.ObjectResult> results = new ArrayList<>();
        PythonSandboxSession sandbox = null;
        boolean taskStarted = false;
        boolean pooled = leases.contains(taskId);
        try {
            for (Input input : inputs) {
                List<ForecastModels.MethodResult> methodResults = new ArrayList<>();
                if (input.cacheKey() != null) {
                    for (String method : methods) {
                        String issue = methodIssue(input, method, horizon);
                        if (issue != null) {
                            methodResults.add(insufficientMethod(method, horizon, issue));
                            continue;
                        }
                        CacheValue value;
                        try {
                            if (sandbox == null) {
                                if (!taskStarted) {
                                    runtime.startTask(taskId);
                                    taskStarted = true;
                                }
                                if (pooled) {
                                    try {
                                        sandbox = leases.borrow(taskId, Duration.ofSeconds(420)).session();
                                    } catch (InterruptedException interrupted) {
                                        Thread.currentThread().interrupt();
                                        throw new IllegalStateException("预测任务等待沙箱被中断", interrupted);
                                    }
                                } else {
                                    sandbox = runtime.openSession(taskId);
                                }
                            }
                            var points = methodHistory(input, method, horizon);
                            var result = runAlgorithm(sandbox, method, points, horizon);
                            value = new CacheValue(result, OffsetDateTime.now(clock.withZone(BUSINESS_ZONE)));
                        } catch (IOException | RuntimeException error) {
                            if (pooled) leases.cancel(taskId);
                            log.warn("预测算法执行失败 method={} errorType={}", method, error.getClass().getName());
                            if (sandbox != null && sandbox.isClosed()) {
                                sandbox = null;
                            }
                            methodResults.add(failedMethod(method, horizon, "预测计算失败，请稍后重试"));
                            continue;
                        }
                        methodResults.add(toMethodResult(value, cutoff));
                    }
                }
                results.add(toObjectResult(input, methodResults));
            }
        } finally {
            if (sandbox != null && !pooled) {
                sandbox.close();
            }
            if (taskStarted) {
                runtime.finishTask(taskId);
            }
        }
        String status = results.stream().allMatch(item -> "COMPLETED".equals(item.status())) ? "COMPLETED"
                : results.stream().allMatch(item -> "INSUFFICIENT_DATA".equals(item.status())) ? "INSUFFICIENT_DATA"
                : results.stream().allMatch(item -> "FAILED".equals(item.status())) ? "FAILED" : "PARTIAL";
        return new ForecastModels.Response(status, cutoff, OffsetDateTime.now(clock.withZone(BUSINESS_ZONE)), results);
    }

    private List<Selection> validate(List<ForecastModels.ObjectRequest> objects, List<String> methods, int horizon) {
        if (objects == null || objects.isEmpty() || methods == null || methods.isEmpty() || horizon < 1 || horizon > 90
                || methods.stream().anyMatch(method -> method == null || !METHODS.contains(method))) {
            throw new IllegalArgumentException("请选择预测对象、有效算法及 1 至 90 天的预测周期");
        }
        List<Selection> selections = new ArrayList<>();
        for (var object : objects) {
            if (object == null || (!"ALL".equals(object.warehouseScope()) && !"SPECIFIC".equals(object.warehouseScope()))) {
                throw new IllegalArgumentException("仓库范围必须为 ALL 或 SPECIFIC");
            }
            Long productId = IdUtil.parseRequiredLongId(object.productId(), "productId");
            Long warehouseId = IdUtil.parseOptionalLongId(object.warehouseId(), "warehouseId");
            if (("ALL".equals(object.warehouseScope()) && warehouseId != null)
                    || ("SPECIFIC".equals(object.warehouseScope()) && warehouseId == null)) {
                throw new IllegalArgumentException("指定仓库必须提供仓库 ID，全部仓库不能指定仓库 ID");
            }
            selections.add(new Selection(object.productId(), productId, object.warehouseScope(), object.warehouseId(), warehouseId));
        }
        if (selections.stream().distinct().count() != selections.size() || methods.stream().distinct().count() != methods.size()) {
            throw new IllegalArgumentException("预测对象或算法不能重复");
        }
        return selections;
    }

    private Input prepare(Selection selection, ForecastMapper.ProductRow product, ForecastMapper.WarehouseRow warehouse,
                          List<ForecastMapper.HistoryRow> rows, LocalDate cutoff,
                          int historyDays) {
        List<String> limitations = new ArrayList<>();
        if (product == null || (selection.warehouseKey() != null && warehouse == null)) {
            limitations.add("商品或仓库不存在，或当前不可查看");
            return new Input(selection, product, warehouse, List.of(), limitations, null, cutoff, List.of());
        }
        if (warehouse != null && warehouse.status() == 0) {
            limitations.add("仓库已停用，预测仅基于历史出库，不代表未来仍会出库");
        }
        var matching = rows.stream().filter(row -> row.productId().equals(selection.productKey())
                && (selection.warehouseKey() == null || row.warehouseId().equals(selection.warehouseKey()))).toList();
        if (matching.isEmpty()) {
            limitations.add("历史范围内没有已确认销售出库，无法预测");
            return new Input(selection, product, warehouse, List.of(), limitations, null, cutoff, List.of());
        }
        // 展示曲线只使用当前单位；若最近 30 天单位不一致，不绘制可能误导的历史曲线。
        boolean displayUnitMismatch = matching.stream().anyMatch(row -> !row.date().isBefore(cutoff.minusDays(29))
                && !product.unitName().equals(row.unitName()));
        List<ForecastModels.Point> history = displayUnitMismatch ? List.of()
                : dailyHistory(matching.stream().filter(row -> product.unitName().equals(row.unitName())).toList(), cutoff);
        if (displayUnitMismatch) {
            limitations.add("最近 30 天历史出库单位不一致，无法展示历史曲线");
        }
        limitations.add("历史无出库的日期按已确认销售出库为零统计，不能代表真实需求为零");
        var lastActualDate = matching.stream().map(ForecastMapper.HistoryRow::date)
                .max(LocalDate::compareTo).orElse(cutoff);
        long trailingZeroDays = ChronoUnit.DAYS.between(lastActualDate, cutoff);
        if (trailingZeroDays > 0) {
            limitations.add("最近 " + trailingZeroDays + " 天（" + lastActualDate.plusDays(1) + " 至 " + cutoff
                    + "）没有已确认销售出库，预测按零处理，可能低估需求；请确认数据是否已同步");
        }
        limitations.add("预测查询最多使用最近 " + historyDays + " 个完整自然日，各算法只使用其训练窗口；销售退货未抵减");
        return new Input(selection, product, warehouse, history, List.copyOf(limitations), DATA_VERSION,
                cutoff, List.copyOf(matching));
    }

    /** 仅从当前方法窗口的第一条记录起补零，不能让别的方法扩大可确认的历史。 */
    private List<ForecastModels.Point> dailyHistory(List<ForecastMapper.HistoryRow> rows, LocalDate cutoff) {
        if (rows.isEmpty()) {
            return List.of();
        }
        Map<LocalDate, Long> totals = new LinkedHashMap<>();
        for (var row : rows) {
            totals.merge(row.date(), row.quantity(), Math::addExact);
        }
        LocalDate first = totals.keySet().stream().min(LocalDate::compareTo).orElseThrow();
        List<ForecastModels.Point> history = new ArrayList<>();
        for (LocalDate day = first; !day.isAfter(cutoff); day = day.plusDays(1)) {
            history.add(new ForecastModels.Point(day, BigDecimal.valueOf(totals.getOrDefault(day, 0L), 2)));
        }
        return List.copyOf(history);
    }

    /** 查询所选方法的并集，另确保图表最多能展示最近 30 天。 */
    private int historyDays(List<String> methods, int horizon) {
        return Math.max(30, methods.stream().mapToInt(method -> trainingDays(method) + horizon + 14).max().orElseThrow());
    }

    /** 每个方法独立截取包含三个回测起点的历史，避免其他方法扩大其输入。 */
    private List<ForecastModels.Point> methodHistory(Input input, String method, int horizon) {
        return dailyHistory(methodRows(input, method, horizon), input.cutoff());
    }

    /** 每个方法仅检查自己的窗口，旧记录不能改变其他方法的起点或单位校验。 */
    private List<ForecastMapper.HistoryRow> methodRows(Input input, String method, int horizon) {
        LocalDate first = input.cutoff().minusDays(trainingDays(method) + horizon + 13L);
        return input.rows().stream().filter(row -> !row.date().isBefore(first)).toList();
    }

    /** 没有有效记录或单位不一致时，不能将该方法的历史作为可信输入。 */
    private String methodIssue(Input input, String method, int horizon) {
        List<ForecastMapper.HistoryRow> rows = methodRows(input, method, horizon);
        if (rows.isEmpty()) {
            return "该算法所需历史范围内没有销售出库";
        }
        if (rows.stream().anyMatch(row -> !input.product().unitName().equals(row.unitName()))) {
            return "历史出库单位不一致，无法直接合并";
        }
        return null;
    }

    private int trainingDays(String method) {
        return ForecastMethod.fromCode(method).trainingDays();
    }

    /** LightGBM 需要日期生成星期特征；其余算法继续只用数量序列。 */
    private ForecastAlgorithmResult runAlgorithm(PythonSandboxSession sandbox, String method,
                                                  List<ForecastModels.Point> points, int horizon) throws IOException {
        List<BigDecimal> history = points.stream().map(ForecastModels.Point::quantity).toList();
        ForecastMethod selected = ForecastMethod.fromCode(method);
        if (selected == ForecastMethod.LIGHTGBM) {
            return runner.runWithDates(sandbox, history,
                    points.stream().map(ForecastModels.Point::date).toList(),
                    method, horizon, selected.trainingDays());
        }
        return runner.run(sandbox, history, method, horizon);
    }

    private String cacheKey(Input input, String method, int horizon) {
        try {
            String value = json.writeValueAsString(List.of(DATA_VERSION, ForecastAlgorithmRunner.ALGORITHM_VERSION,
                    MATERIALIZATION_VERSION, input.selection().productId(), input.selection().scope(),
                    input.selection().warehouseId() == null ? "ALL" : input.selection().warehouseId(),
                    input.product().unitName(), ForecastMethod.fromCode(method).trainingDays(),
                    ForecastMethod.fromCode(method).cacheVersion(),
                    method, horizon, methodHistory(input, method, horizon)));
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (JsonProcessingException | NoSuchAlgorithmException error) {
            throw new IllegalStateException("无法生成预测输入标识", error);
        }
    }

    private ForecastModels.MethodResult toMethodResult(CacheValue value, LocalDate cutoff) {
        var result = value.result();
        var residualStd = result.backtest() == null ? null : result.backtest().residualStd();
        List<ForecastModels.Point> points = new ArrayList<>();
        for (int index = 0; index < result.forecast().size(); index++) {
            var quantity = result.forecast().get(index);
            BigDecimal lower = null;
            BigDecimal upper = null;
            if (residualStd != null && index < residualStd.size() && residualStd.get(index) != null) {
                var delta = residualStd.get(index).multiply(INTERVAL_Z).setScale(2, RoundingMode.HALF_UP);
                lower = quantity.subtract(delta).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
                upper = quantity.add(delta).setScale(2, RoundingMode.HALF_UP);
            }
            points.add(new ForecastModels.Point(cutoff.plusDays(index + 1L), quantity, lower, upper));
        }
        return new ForecastModels.MethodResult(result.method(), result.status(), result.algorithmVersion(),
                result.parameters(), points, result.backtest(), result.limitations(), value.calculatedAt());
    }

    private ForecastModels.MethodResult failedMethod(String method, int horizon, String reason) {
        return new ForecastModels.MethodResult(method, "FAILED", ForecastAlgorithmRunner.ALGORITHM_VERSION, Map.of(),
                List.of(), new ForecastAlgorithmResult.Backtest("INSUFFICIENT_DATA", horizon, 0, null, null, null, reason),
                List.of(reason), null);
    }

    private ForecastModels.MethodResult insufficientMethod(String method, int horizon, String reason) {
        return new ForecastModels.MethodResult(method, "INSUFFICIENT_DATA", ForecastAlgorithmRunner.ALGORITHM_VERSION, Map.of(),
                List.of(), new ForecastAlgorithmResult.Backtest("INSUFFICIENT_DATA", horizon, 0, null, null, null, reason),
                List.of(reason), null);
    }

    private ForecastModels.ObjectResult toObjectResult(Input input, List<ForecastModels.MethodResult> methods) {
        boolean notFound = input.product() == null || (input.selection().warehouseKey() != null && input.warehouse() == null);
        String status = notFound ? "FAILED" : input.cacheKey() == null ? "INSUFFICIENT_DATA"
                : methods.stream().allMatch(method -> "COMPLETED".equals(method.status())) ? "COMPLETED"
                : methods.stream().anyMatch(method -> "COMPLETED".equals(method.status())) ? "PARTIAL"
                : methods.stream().anyMatch(method -> "FAILED".equals(method.status())) ? "FAILED" : "INSUFFICIENT_DATA";
        return new ForecastModels.ObjectResult(input.selection().productId(), input.product() == null ? "" : input.product().name(),
                input.selection().scope(), input.selection().warehouseId(),
                input.warehouse() == null ? (input.selection().warehouseKey() == null ? "全部仓库" : null) : input.warehouse().name(),
                input.warehouse() == null ? null : input.warehouse().status(),
                input.product() == null ? "" : input.product().unitName(), status, input.history(), methods, input.limitations());
    }
}
