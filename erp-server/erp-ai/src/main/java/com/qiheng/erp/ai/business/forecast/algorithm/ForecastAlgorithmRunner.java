package com.qiheng.erp.ai.business.forecast.algorithm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.business.forecast.domain.ForecastMethod;
import com.qiheng.erp.ai.capability.python.PythonSandboxSession;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Base64;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

/** 将受控算法和结构化参数交给现有 Python 沙箱执行。 */
@Component
public final class ForecastAlgorithmRunner {
    public static final String ALGORITHM_VERSION = "forecast-v5";
    private static final int TIMEOUT_SECONDS = 60;
    private static final int PREVIEW_BYTES = 65536;
    private final ObjectMapper mapper;
    private final String commonScript;
    private final Map<ForecastMethod, String> methodScripts = new EnumMap<>(ForecastMethod.class);

    /** 加载固定脚本，算法内容不由模型或请求生成。 */
    public ForecastAlgorithmRunner(ObjectMapper mapper) throws IOException {
        this.mapper = mapper;
        this.commonScript = new ClassPathResource("forecast/forecast_common.py").getContentAsString(StandardCharsets.UTF_8);
        for (ForecastMethod method : ForecastMethod.values()) {
            String path = "forecast/methods/" + method.script() + ".py";
            methodScripts.put(method, new ClassPathResource(path).getContentAsString(StandardCharsets.UTF_8));
        }
    }

    /**
     * 对一条按日序列执行指定算法和滚动回测；不需要日期的方法使用该重载。
     *
     * @param session 当前任务沙箱，由调用方管理生命周期
     * @param history 已按时间顺序整理的真实非负历史数量
     * @param method 固定算法编码
     * @param horizon 预测天数，范围 1 至 90
     * @return 算法结果或数据不足原因
     * @throws IOException 解析沙箱响应失败
     */
    public ForecastAlgorithmResult run(PythonSandboxSession session, List<BigDecimal> history,
                                       String method, int horizon) throws IOException {
        ForecastMethod selected = ForecastMethod.fromCode(method);
        return run(session, history, List.of(), method, horizon, selected.trainingDays());
    }

    /**
     * 带日期的执行入口，供 LightGBM 生成星期特征和按日期回测。
     *
     * @param session 当前任务沙箱，由调用方管理生命周期
     * @param history 已按时间顺序整理的真实非负历史数量
     * @param dates 与 history 一一对应的自然日
     * @param method 固定算法编码
     * @param horizon 预测天数，范围 1 至 90
     * @param trainingWindow 该算法使用的训练窗口天数
     * @return 算法结果或数据不足原因
     * @throws IOException 解析沙箱响应失败
     */
    public ForecastAlgorithmResult runWithDates(PythonSandboxSession session, List<BigDecimal> history,
                                                 List<LocalDate> dates, String method, int horizon,
                                                 int trainingWindow) throws IOException {
        return run(session, history, dates, method, horizon, trainingWindow);
    }

    private ForecastAlgorithmResult run(PythonSandboxSession session, List<BigDecimal> history,
                                        List<LocalDate> dates, String method, int horizon,
                                        int trainingWindow) throws IOException {
        ForecastMethod selected;
        try {
            selected = ForecastMethod.fromCode(method);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("预测方法、历史数据或天数无效");
        }
        if (session == null || history == null || horizon < 1 || horizon > 90
                || trainingWindow < 1
                || dates == null
                || (selected == ForecastMethod.LIGHTGBM && dates.size() != history.size())
                || (!dates.isEmpty() && dates.size() != history.size())
                || history.stream().anyMatch(value -> value == null || value.signum() < 0)) {
            throw new IllegalArgumentException("预测方法、历史数据或天数无效");
        }
        List<String> dateTexts = dates.stream().map(LocalDate::toString).toList();
        byte[] request = mapper.writeValueAsBytes(Map.of(
                "history", history,
                "dates", dateTexts,
                "method", method,
                "horizon", horizon,
                "trainingWindow", trainingWindow));
        String encoded = Base64.getEncoder().encodeToString(request);
        String code = "FORECAST_REQUEST_B64 = '" + encoded + "'\n" + methodScripts.get(selected) + "\n" + commonScript;
        var execution = session.execute(code, TIMEOUT_SECONDS, PREVIEW_BYTES);
        if (!execution.success()) {
            throw new IllegalStateException("预测算法执行失败: " + execution.errorType());
        }
        String output = execution.stdout();
        if (execution.stdoutTruncated()) {
            var bytes = new ByteArrayOutputStream();
            session.readOutput(execution, bytes);
            output = bytes.toString(StandardCharsets.UTF_8);
        }
        ForecastAlgorithmResult result = mapper.readValue(output, ForecastAlgorithmResult.class);
        if (!method.equals(result.method()) || !ALGORITHM_VERSION.equals(result.algorithmVersion())
                || result.backtest() == null || result.forecast() == null
                || ("COMPLETED".equals(result.status()) && result.forecast().size() != horizon)) {
            throw new IllegalStateException("预测算法结果不符合约定");
        }
        return result;
    }
}
