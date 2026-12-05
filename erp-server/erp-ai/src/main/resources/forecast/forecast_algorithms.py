"""固定需求预测及按请求跨度滚动回测；输入由服务端序列化。"""

import base64
import json
import math
from decimal import Decimal, ROUND_HALF_UP

VERSION = 'forecast-v2'
METHODS = {'NAIVE', 'MOVING_AVERAGE', 'HOLT', 'SEASONAL_NAIVE', 'CROSTON'}


def _parameters(method):
    return {
        'NAIVE': {},
        'MOVING_AVERAGE': {'window': 7, 'multiStep': 'FIXED_MEAN'},
        'HOLT': {'alpha': 0.3, 'beta': 0.1},
        'SEASONAL_NAIVE': {'period': 7},
        'CROSTON': {'alpha': 0.2, 'minimumEvents': 4},
    }[method]


def _reason(method, values):
    minimum = {'NAIVE': 1, 'MOVING_AVERAGE': 7, 'HOLT': 8,
               'SEASONAL_NAIVE': 7, 'CROSTON': 1}[method]
    if len(values) < minimum:
        return f'{method} 至少需要 {minimum} 期历史'
    if method == 'CROSTON' and sum(value > 0 for value in values) < 4:
        return 'Croston 至少需要 4 次非零需求'
    return None


def _holt(values, horizon):
    level = values[0]
    trend = values[1] - values[0]
    for value in values[1:]:
        previous = level
        level = 0.3 * value + 0.7 * (level + trend)
        trend = 0.1 * (level - previous) + 0.9 * trend
    return [level + (step + 1) * trend for step in range(horizon)]


def _forecast(method, values, horizon):
    if method == 'NAIVE':
        return [values[-1]] * horizon
    if method == 'MOVING_AVERAGE':
        return [sum(values[-7:]) / 7] * horizon
    if method == 'SEASONAL_NAIVE':
        return [values[-7 + step % 7] for step in range(horizon)]
    if method == 'HOLT':
        return [max(0.0, value) for value in _holt(values, horizon)]
    events = [(index, value) for index, value in enumerate(values) if value > 0]
    size = events[0][1]
    interval = events[1][0] - events[0][0]
    previous = events[0][0]
    for index, value in events[1:]:
        size = 0.2 * value + 0.8 * size
        interval = 0.2 * (index - previous) + 0.8 * interval
        previous = index
    return [size / interval] * horizon


def _backtest(method, values, horizon):
    # 只使用每个回测起点之前的历史，验证跨度与用户预测跨度一致。
    errors = []
    samples = 0
    latest_origin = len(values) - horizon
    for offset in range(3):
        origin = latest_origin - offset * 7
        training = values[:max(origin, 0)]
        if origin <= 0 or _reason(method, training):
            continue
        predicted = _forecast(method, training, horizon)
        actual = values[origin:origin + horizon]
        errors.extend(prediction - observation for prediction, observation in zip(predicted, actual))
        samples += 1
    if samples < 3:
        return {'status': 'INSUFFICIENT_DATA', 'horizon': horizon, 'sampleCount': samples,
                'mae': None, 'bias': None, 'reason': '不足三个完整回测起点'}
    return {'status': 'COMPLETED', 'horizon': horizon, 'sampleCount': samples,
            'mae': sum(abs(error) for error in errors) / len(errors),
            'bias': sum(errors) / len(errors), 'reason': None}


def run_request(request):
    """执行单序列单算法预测；业务数据口径由调用方在进入前确认。"""
    method = request.get('method')
    horizon = request.get('horizon')
    history = request.get('history')
    if method not in METHODS or not isinstance(horizon, int) or isinstance(horizon, bool) or not 1 <= horizon <= 90:
        raise ValueError('预测方法或天数无效')
    if not isinstance(history, list) or any(
            isinstance(value, bool) or not isinstance(value, (int, float)) or not math.isfinite(value) or value < 0
            for value in history):
        raise ValueError('历史需求必须是有限的非负数字')
    values = [float(value) for value in history]
    reason = _reason(method, values)
    backtest = {'status': 'INSUFFICIENT_DATA', 'horizon': horizon, 'sampleCount': 0,
                'mae': None, 'bias': None, 'reason': reason}
    result = {'status': 'INSUFFICIENT_DATA' if reason else 'COMPLETED', 'method': method,
              'algorithmVersion': VERSION, 'parameters': _parameters(method), 'forecast': [],
              'backtest': backtest, 'limitations': [reason] if reason else []}
    if not reason:
        # 只在最终输出时保留两位；内部平滑和回测仍使用完整精度。
        result['forecast'] = [float(Decimal(str(value)).quantize(Decimal('0.01'), rounding=ROUND_HALF_UP))
                              for value in _forecast(method, values, horizon)]
        result['backtest'] = _backtest(method, values, horizon)
        if method == 'HOLT' and any(value < 0 for value in _holt(values, horizon)):
            result['limitations'].append('负数预测截断为零')
    return result


if __name__ == '__main__':
    request = json.loads(base64.b64decode(FORECAST_REQUEST_B64).decode('utf-8'))
    print(json.dumps(run_request(request), ensure_ascii=False, allow_nan=False))
