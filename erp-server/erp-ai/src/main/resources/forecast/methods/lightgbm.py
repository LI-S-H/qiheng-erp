from datetime import date

METHOD = 'LIGHTGBM'
MIN_HISTORY_DAYS = 29
LAGS = (1, 7, 14, 28)
NUM_BOOST_ROUND = 200
PARAMS = {
    # 修改任何参数或依赖版本时，必须同步更新 ForecastMethod.LIGHTGBM.cacheVersion。
    'objective': 'poisson',
    'metric': 'mae',
    'num_leaves': 15,
    'min_data_in_leaf': 10,
    'learning_rate': 0.05,
    'feature_fraction': 0.9,
    'bagging_fraction': 1.0,
    'bagging_freq': 0,
    'lambda_l2': 1.0,
    'seed': 42,
    'bagging_seed': 42,
    'feature_fraction_seed': 42,
    'deterministic': True,
    'force_row_wise': True,
    'num_threads': 1,
    'verbosity': -1,
}


def _version():
    try:
        import lightgbm
        return lightgbm.__version__
    except Exception:
        return 'unavailable'


def _parameters():
    return {
        'lightgbmVersion': _version(),
        'objective': PARAMS['objective'],
        'numLeaves': PARAMS['num_leaves'],
        'learningRate': PARAMS['learning_rate'],
        'numBoostRound': NUM_BOOST_ROUND,
        'minDataInLeaf': PARAMS['min_data_in_leaf'],
        'seed': PARAMS['seed'],
    }


def _reason(values):
    if len(values) < MIN_HISTORY_DAYS:
        return 'LightGBM 至少需要 %d 天历史' % MIN_HISTORY_DAYS
    # 前 28 天只用于构造滞后特征；真正参与训练的标签从第 29 天开始。
    if not any(value > 0 for value in values[max(LAGS):]):
        return '最近训练样本销量全为零，无法训练'
    return None


def _feature_row(history, target_date):
    """用目标日之前的真实/预测销量构造一行特征。"""
    lag_values = [history[-lag] for lag in LAGS]
    mean_7 = sum(history[-7:]) / 7.0
    mean_28 = sum(history[-28:]) / 28.0
    weekday = target_date.weekday()
    return lag_values + [mean_7, mean_28, float(weekday), float(weekday >= 5)]


def _training_rows(values, dates):
    rows = []
    labels = []
    for index in range(max(LAGS), len(values)):
        target = dates[index]
        rows.append(_feature_row(values[:index], target))
        labels.append(values[index])
    return rows, labels


def _forecast_lightgbm(values, horizon, dates, future_dates):
    import lightgbm as lgb
    import numpy as np

    parsed_dates = [date.fromisoformat(value) for value in dates]
    if len(parsed_dates) != len(values):
        raise ValueError('日期必须与历史逐日对应')
    rows, labels = _training_rows(values, parsed_dates)
    if not rows:
        raise ValueError('没有可用的训练样本')

    dataset = lgb.Dataset(np.asarray(rows, dtype=float), label=np.asarray(labels, dtype=float))
    booster = lgb.train(PARAMS, dataset, num_boost_round=NUM_BOOST_ROUND)

    history = list(values)
    predictions = []
    for value in future_dates:
        target = date.fromisoformat(value)
        sample = np.asarray([_feature_row(history, target)], dtype=float)
        predicted = max(0.0, float(booster.predict(sample)[0]))
        predictions.append(predicted)
        history.append(predicted)
    return predictions


def _limitations(values, horizon):
    return [
        'LightGBM 逐日递推预测，预测误差可能随天数累积',
        '历史无出库的日期按零补齐，零销量不代表真实需求为零',
        '模型使用最近 %d 天历史，长期缺货或停售会使结果偏离真实需求' % len(values),
    ]
