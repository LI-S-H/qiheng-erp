"""与一个固定算法脚本拼接运行；输入由服务端序列化。"""

import base64
import json
import math
from datetime import date, timedelta
from decimal import Decimal, ROUND_HALF_UP

VERSION = 'forecast-v5'


def _parse_dates(dates):
    parsed = [date.fromisoformat(value) for value in dates]
    for previous, current in zip(parsed, parsed[1:]):
        if (current - previous).days != 1:
            raise ValueError('日期必须连续')
    return parsed


def _future_dates(last_date, horizon):
    start = date.fromisoformat(last_date) + timedelta(days=1)
    return [(start + timedelta(days=index)).isoformat() for index in range(horizon)]


def _backtest(values, horizon, window, dates):
    # 每个回测起点只使用当时已知的历史，预测跨度与请求一致。
    errors = []
    errors_by_horizon = [[] for _ in range(horizon)]
    samples = 0
    failed = 0
    latest_origin = len(values) - horizon
    for offset in range(3):
        origin = latest_origin - offset * 7
        start = max(0, origin - window)
        training = values[start:max(origin, 0)]
        if origin <= 0 or _reason(training):
            continue
        if METHOD == 'LIGHTGBM':
            if len(dates) != len(values):
                continue
            training_dates = dates[start:origin]
            future_dates = dates[origin:origin + horizon]
            if len(training_dates) != len(training) or len(future_dates) != horizon:
                continue
            try:
                predicted = _forecast_lightgbm(training, horizon, training_dates, future_dates)
            except Exception:
                # 单个回测起点失败不应丢弃已经算出的当前预测。
                failed += 1
                continue
        else:
            try:
                predicted = _forecast(training, horizon)
            except Exception:
                failed += 1
                continue
        actual = values[origin:origin + horizon]
        for index, (prediction, observation) in enumerate(zip(predicted, actual)):
            error = prediction - observation
            errors.append(error)
            errors_by_horizon[index].append(error)
        samples += 1
    if samples < 3:
        reason = ('有 %d 个回测起点计算失败，仅 %d 个可用' % (failed, samples)
                  if failed else '不足三个完整回测起点')
        return {'status': 'INSUFFICIENT_DATA', 'horizon': horizon, 'sampleCount': samples,
                'mae': None, 'bias': None, 'residualStd': None, 'reason': reason}
    residual_std = []
    for horizon_errors in errors_by_horizon:
        if len(horizon_errors) < 2:
            residual_std.append(None)
            continue
        mean = sum(horizon_errors) / len(horizon_errors)
        variance = sum((error - mean) ** 2 for error in horizon_errors) / (len(horizon_errors) - 1)
        residual_std.append(round(math.sqrt(variance), 6))
    return {'status': 'COMPLETED', 'horizon': horizon, 'sampleCount': samples,
            'mae': sum(abs(error) for error in errors) / len(errors),
            'bias': sum(errors) / len(errors), 'residualStd': residual_std, 'reason': None}


def run_request(request):
    """执行单序列预测，调用方负责准备对应算法所需的历史。"""
    method = request.get('method')
    horizon = request.get('horizon')
    history = request.get('history')
    window = request.get('trainingWindow')
    dates = request.get('dates') or []
    if method != METHOD or not isinstance(horizon, int) or isinstance(horizon, bool) or not 1 <= horizon <= 90:
        raise ValueError('预测方法或天数无效')
    if not isinstance(window, int) or isinstance(window, bool) or window < 1:
        raise ValueError('训练窗口无效')
    if not isinstance(history, list) or any(
            isinstance(value, bool) or not isinstance(value, (int, float)) or not math.isfinite(value) or value < 0
            for value in history):
        raise ValueError('历史需求必须是有限的非负数字')
    if method == 'LIGHTGBM':
        if not isinstance(dates, list) or len(dates) != len(history):
            raise ValueError('日期必须与历史逐日对应')
        _parse_dates(dates)

    values = [float(value) for value in history]
    training = values[-window:]
    training_dates = dates[-window:]
    reason = _reason(training)
    backtest = {'status': 'INSUFFICIENT_DATA', 'horizon': horizon, 'sampleCount': 0,
                'mae': None, 'bias': None, 'residualStd': None, 'reason': reason}
    parameters = _parameters()
    parameters['trainingWindow'] = window
    result = {'status': 'INSUFFICIENT_DATA' if reason else 'COMPLETED', 'method': method,
              'algorithmVersion': VERSION, 'parameters': parameters, 'forecast': [],
              'backtest': backtest, 'limitations': [reason] if reason else []}
    if not reason:
        if METHOD == 'LIGHTGBM':
            future_dates = _future_dates(dates[-1], horizon)
            forecast = _forecast_lightgbm(training, horizon, training_dates, future_dates)
        else:
            forecast = _forecast(training, horizon)
        # 内部计算保留完整精度，最终输出才按半入规则保留两位。
        result['forecast'] = [float(Decimal(str(value)).quantize(Decimal('0.01'), rounding=ROUND_HALF_UP))
                              for value in forecast]
        result['backtest'] = _backtest(values, horizon, window, dates)
        result['limitations'].extend(_limitations(training, horizon))
    return result


if __name__ == '__main__':
    request = json.loads(base64.b64decode(FORECAST_REQUEST_B64).decode('utf-8'))
    print(json.dumps(run_request(request), ensure_ascii=False, allow_nan=False))
