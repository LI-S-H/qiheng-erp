METHOD = 'CROSTON'


def _parameters():
    return {'alpha': 0.2, 'minimumEvents': 4}


def _reason(values):
    if len(values) < 1:
        return 'CROSTON 至少需要 1 期历史'
    if sum(value > 0 for value in values) < 4:
        return 'Croston 至少需要 4 次非零需求'
    return None


def _forecast(values, horizon):
    events = [(index, value) for index, value in enumerate(values) if value > 0]
    size = events[0][1]
    interval = events[1][0] - events[0][0]
    previous = events[0][0]
    for index, value in events[1:]:
        size = 0.2 * value + 0.8 * size
        interval = 0.2 * (index - previous) + 0.8 * interval
        previous = index
    return [size / interval] * horizon


def _limitations(values, horizon):
    return []
