# 需求预测方法说明

预测由 `forecastDemand` 完成；本文件用于理解方法特点和选型，不需要自己实现。

| 编码 | 适用场景 | 训练窗口 | 主要限制 |
|---|---|---|---|
| MOVING_AVERAGE | 平稳、无趋势 | 7 天 | 对近期变化反应慢，不能预测拐点 |
| HOLT | 持续趋势 | 90 天 | 不处理季节性 |
| SEASONAL_NAIVE | 季节性基准 | 7 天 | 只适合有明显周期且周期稳定的序列 |
| CROSTON | 间歇性、零值多 | 180 天 | 需求连续稳定时不适用 |
| HOLT_WINTERS | 明显季节性 | 120 天 | 历史不足两个周期时不稳定 |
| TSB | 间歇性需求 | 180 天 | 对参数和零值比例敏感 |
| LIGHTGBM | 历史充分、非线性 | 180 天 | 需要日期特征，解释性弱 |

## 选型提示

- 先用 MOVING_AVERAGE 或 HOLT 看基本形态。
- 需要基准对照时，加 SEASONAL_NAIVE 或 MOVING_AVERAGE。
- 零值多、出单不连续时，用 CROSTON 或 TSB。
- 有明显周或季节周期时，用 HOLT_WINTERS。
- 移动平均和 Holt 不建模周内季节性；历史超过 8 周时先检查周内规律，必要时加 HOLT_WINTERS 或 SEASONAL_NAIVE 对照。
- 历史充分且需要机器学习时，再用 LIGHTGBM。

## 数据要求

- 使用已确认销售出库，按日汇总。
- 历史长度不足时，工具返回 `INSUFFICIENT_DATA`，不要强行预测。
- 单位不一致时，工具会在 `note` 里说明，不能直接合并。