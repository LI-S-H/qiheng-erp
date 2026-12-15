package com.qiheng.erp.ai.business.forecast.domain;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 固定预测方法及其训练窗口。
 *
 * <p>训练窗口是各算法实际使用的历史天数；查询历史时再叠加预测天数和回测起点间隔，
 * 不在枚举里保存派生值。新增算法时只改这里，Java 与 Python 共用同一窗口。</p>
 */
public enum ForecastMethod {
    MOVING_AVERAGE("MOVING_AVERAGE", "moving_average", 7, "v1"),
    HOLT("HOLT", "holt", 90, "v1"),
    SEASONAL_NAIVE("SEASONAL_NAIVE", "seasonal_naive", 7, "v1"),
    CROSTON("CROSTON", "croston", 180, "v1"),
    HOLT_WINTERS("HOLT_WINTERS", "holt_winters", 120, "v1"),
    TSB("TSB", "tsb", 180, "v1"),
    LIGHTGBM("LIGHTGBM", "lightgbm", 180,
            "lightgbm-4.5.0-poisson-200-seed42-lr0.05-leaves15-min10-bag1.0-frac0.9-l2-1.0");

    private final String code;
    private final String script;
    private final int trainingDays;
    private final String cacheVersion;

    ForecastMethod(String code, String script, int trainingDays, String cacheVersion) {
        this.code = code;
        this.script = script;
        this.trainingDays = trainingDays;
        this.cacheVersion = cacheVersion;
    }

    /** 接口和前端使用的方法编码。 */
    public String code() {
        return code;
    }

    /** Python 脚本文件名，不含扩展名。 */
    public String script() {
        return script;
    }

    /** 训练窗口天数。 */
    public int trainingDays() {
        return trainingDays;
    }

    /** 方法实现/依赖/参数版本，参与缓存标识。 */
    public String cacheVersion() {
        return cacheVersion;
    }

    /** 按接口编码查找方法，未知方法直接拒绝。 */
    public static ForecastMethod fromCode(String code) {
        return Arrays.stream(values())
                .filter(method -> method.code.equals(code))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("预测算法无效"));
    }

    /** 支持的方法编码集合，供请求校验使用。 */
    public static Set<String> codes() {
        return Arrays.stream(values()).map(ForecastMethod::code).collect(Collectors.toUnmodifiableSet());
    }
}
