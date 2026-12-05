"""与一个固定算法脚本拼接运行；输入由服务端序列化。"""

import base64
import json
import math
from decimal import Decimal, ROUND_HALF_UP

VERSION = 'forecast-v3'
TRAINING_WINDOWS = {'NAIVE': 1, 'MOVING_AVERAGE': 7, 'SEASONAL_NAIVE': 7, 'HOLT': 90, 'CROSTON': 180}


def _backtest(values, horizon):
    # 每个回测起点只使用当时已知的历史，预测跨度与请求一致。
    errors = []
    samples = 0
    latest_origin = len(values) - horizon
    for offset in range(3):
        origin = latest_origin - offset * 7
        training = values[max(0, origin - TRAINING_WINDOWS[METHOD]):max(origin, 0)]
        if origin <= 0 or _reason(training):
            continue
        predicted = _forecast(training, horizon)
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
    """执行单序列预测，调用方负责准备对应算法所需的历史。"""
    method = request.get('method')
    horizon = request.get('horizon')
    history = request.get('history')
    if method != METHOD or not isinstance(horizon, int) or isinstance(horizon, bool) or not 1 <= horizon <= 90:
        raise ValueError('预测方法或天数无效')
    if not isinstance(history, list) or any(
            isinstance(value, bool) or not isinstance(value, (int, float)) or not math.isfinite(value) or value < 0
            for value in history):
        raise ValueError('历史需求必须是有限的非负数字')
    values = [float(value) for value in history]
    training = values[-TRAINING_WINDOWS[METHOD]:]
    reason = _reason(training)
    backtest = {'status': 'INSUFFICIENT_DATA', 'horizon': horizon, 'sampleCount': 0,
                'mae': None, 'bias': None, 'reason': reason}
    result = {'status': 'INSUFFICIENT_DATA' if reason else 'COMPLETED', 'method': method,
              'algorithmVersion': VERSION, 'parameters': _parameters(), 'forecast': [],
              'backtest': backtest, 'limitations': [reason] if reason else []}
    if not reason:
        # 内部计算保留完整精度，最终输出才按半入规则保留两位。
        result['forecast'] = [float(Decimal(str(value)).quantize(Decimal('0.01'), rounding=ROUND_HALF_UP))
                              for value in _forecast(training, horizon)]
        result['backtest'] = _backtest(values, horizon)
        result['limitations'].extend(_limitations(training, horizon))
    return result


if __name__ == '__main__':
    request = json.loads(base64.b64decode(FORECAST_REQUEST_B64).decode('utf-8'))
    print(json.dumps(run_request(request), ensure_ascii=False, allow_nan=False))
