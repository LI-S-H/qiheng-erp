METHOD = 'HOLT'


def _parameters():
    return {'alpha': 0.3, 'beta': 0.1}


def _reason(values):
    return 'HOLT 至少需要 8 期历史' if len(values) < 8 else None


def _holt(values, horizon):
    level = values[0]
    trend = values[1] - values[0]
    for value in values[1:]:
        previous = level
        level = 0.3 * value + 0.7 * (level + trend)
        trend = 0.1 * (level - previous) + 0.9 * trend
    return [level + (step + 1) * trend for step in range(horizon)]


def _forecast(values, horizon):
    return [max(0.0, value) for value in _holt(values, horizon)]


def _limitations(values, horizon):
    return ['负数预测截断为零'] if any(value < 0 for value in _holt(values, horizon)) else []
