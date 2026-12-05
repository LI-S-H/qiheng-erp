METHOD = 'HOLT_WINTERS'
PERIOD = 7
ALPHA = 0.3
BETA = 0.1
GAMMA = 0.2


def _parameters():
    return {'period': PERIOD, 'alpha': ALPHA, 'beta': BETA, 'gamma': GAMMA}


def _reason(values):
    return 'Holt-Winters 至少需要 28 天历史' if len(values) < 28 else None


def _raw_forecast(values, horizon):
    first_mean = sum(values[:PERIOD]) / PERIOD
    second_mean = sum(values[PERIOD:2 * PERIOD]) / PERIOD
    level = first_mean
    trend = (second_mean - first_mean) / PERIOD
    seasonal = [value - first_mean for value in values[:PERIOD]]
    for index in range(PERIOD, len(values)):
        value = values[index]
        position = index % PERIOD
        previous_level = level
        previous_trend = trend
        previous_season = seasonal[position]
        level = ALPHA * (value - previous_season) + (1 - ALPHA) * (previous_level + previous_trend)
        trend = BETA * (level - previous_level) + (1 - BETA) * previous_trend
        seasonal[position] = GAMMA * (value - previous_level - previous_trend) + (1 - GAMMA) * previous_season
    return [level + (step + 1) * trend + seasonal[(len(values) + step) % PERIOD]
            for step in range(horizon)]


def _forecast(values, horizon):
    return [max(0.0, value) for value in _raw_forecast(values, horizon)]


def _limitations(values, horizon):
    return ['负数预测截断为零'] if any(value < 0 for value in _raw_forecast(values, horizon)) else []
