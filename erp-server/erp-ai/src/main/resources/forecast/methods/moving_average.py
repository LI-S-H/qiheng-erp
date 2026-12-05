METHOD = 'MOVING_AVERAGE'


def _parameters():
    return {'window': 7, 'multiStep': 'FIXED_MEAN'}


def _reason(values):
    return 'MOVING_AVERAGE 至少需要 7 期历史' if len(values) < 7 else None


def _forecast(values, horizon):
    return [sum(values[-7:]) / 7] * horizon


def _limitations(values, horizon):
    return []
