METHOD = 'SEASONAL_NAIVE'


def _parameters():
    return {'period': 7}


def _reason(values):
    return 'SEASONAL_NAIVE 至少需要 7 期历史' if len(values) < 7 else None


def _forecast(values, horizon):
    return [values[-7 + step % 7] for step in range(horizon)]


def _limitations(values, horizon):
    return []
