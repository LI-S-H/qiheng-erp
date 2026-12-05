METHOD = 'NAIVE'


def _parameters():
    return {}


def _reason(values):
    return 'NAIVE 至少需要 1 期历史' if len(values) < 1 else None


def _forecast(values, horizon):
    return [values[-1]] * horizon


def _limitations(values, horizon):
    return []
