METHOD = 'TSB'
INITIAL_DAYS = 14
PROBABILITY_ALPHA = 0.2
DEMAND_ALPHA = 0.2


def _parameters():
    return {'probabilityAlpha': PROBABILITY_ALPHA, 'demandAlpha': DEMAND_ALPHA}


def _reason(values):
    if len(values) < 28:
        return 'TSB 至少需要 28 天历史'
    if sum(value > 0 for value in values) < 4:
        return 'TSB 至少需要 4 次非零销量日'
    return None


def _forecast(values, horizon):
    initial_positive = [value for value in values[:INITIAL_DAYS] if value > 0]
    probability = len(initial_positive) / INITIAL_DAYS
    demand = sum(initial_positive) / len(initial_positive) if initial_positive else None
    for value in values[INITIAL_DAYS:]:
        occurred = value > 0
        probability = PROBABILITY_ALPHA * float(occurred) + (1 - PROBABILITY_ALPHA) * probability
        if occurred:
            # 回测窗口可能以连续零值开头，首次有销量时才初始化需求量。
            demand = value if demand is None else DEMAND_ALPHA * value + (1 - DEMAND_ALPHA) * demand
    return [probability * demand] * horizon


def _limitations(values, horizon):
    return []
