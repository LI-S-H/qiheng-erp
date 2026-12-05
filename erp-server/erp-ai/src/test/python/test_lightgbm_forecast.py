from datetime import date, timedelta
from pathlib import Path
import unittest

try:
    import lightgbm  # noqa: F401
    HAS_LIGHTGBM = True
except Exception:
    HAS_LIGHTGBM = False


ROOT = Path(__file__).resolve().parents[2] / 'main' / 'resources' / 'forecast'
WINDOW = 180


def load_lightgbm():
    scope = {'__name__': 'forecast_test'}
    source = (ROOT / 'methods' / 'lightgbm.py').read_text(encoding='utf-8')
    source += '\n' + (ROOT / 'forecast_common.py').read_text(encoding='utf-8')
    exec(compile(source, '<forecast>', 'exec'), scope)
    return scope


def dates_from(start, length):
    return [(start + timedelta(days=index)).isoformat() for index in range(length)]


class LightGbmForecastTest(unittest.TestCase):
    def test_requires_29_days_and_nonzero_history(self):
        scope = load_lightgbm()
        self.assertIn('至少需要 29 天', scope['_reason']([1] * 28))
        self.assertIn('全为零', scope['_reason']([0] * 29))
        self.assertIsNone(scope['_reason']([0] * 28 + [1]))

    @unittest.skipUnless(HAS_LIGHTGBM, 'lightgbm 未安装')
    def test_training_labels_all_zero_returns_insufficient(self):
        run = load_lightgbm()['run_request']
        for history in ([1.0] + [0.0] * 28,
                        [1.0] * 28 + [0.0] * 152,
                        [1.0] * 28 + [0.0] * 16):
            request = {'method': 'LIGHTGBM', 'history': history, 'horizon': 1,
                       'trainingWindow': WINDOW,
                       'dates': dates_from(date(2026, 1, 1), len(history))}
            with self.subTest(length=len(history)):
                result = run(request)
                self.assertEqual(result['status'], 'INSUFFICIENT_DATA')
                self.assertEqual(result['forecast'], [])
        completed = run({'method': 'LIGHTGBM', 'history': [0.0] * 28 + [1.0],
                         'horizon': 1, 'trainingWindow': WINDOW,
                         'dates': dates_from(date(2026, 1, 1), 29)})
        self.assertEqual(completed['status'], 'COMPLETED')

    @unittest.skipUnless(HAS_LIGHTGBM, 'lightgbm 未安装')
    def test_backtest_failure_is_reported_separately(self):
        scope = load_lightgbm()
        original = scope['_forecast_lightgbm']
        calls = [0]

        def failing(*args):
            calls[0] += 1
            if calls[0] >= 2:
                raise RuntimeError('backtest failed')
            return original(*args)

        scope['_forecast_lightgbm'] = failing
        history = [float(index % 7 + 1) for index in range(44)]
        result = scope['run_request']({
            'method': 'LIGHTGBM', 'history': history, 'horizon': 1,
            'trainingWindow': WINDOW, 'dates': dates_from(date(2026, 1, 1), len(history))})
        self.assertEqual(result['status'], 'COMPLETED')
        self.assertEqual(result['backtest']['status'], 'INSUFFICIENT_DATA')
        self.assertIn('回测起点计算失败', result['backtest']['reason'])

    def test_feature_row_contains_lags_rolling_and_calendar(self):
        scope = load_lightgbm()
        history = [float(value) for value in range(1, 29)]
        row = scope['_feature_row'](history, date(2026, 12, 5))
        self.assertEqual(len(row), 8)
        self.assertEqual(row[:4], [28.0, 22.0, 15.0, 1.0])
        self.assertAlmostEqual(row[4], 25.0)
        self.assertAlmostEqual(row[5], 14.5)
        self.assertEqual(row[6], 5.0)  # 2026-12-05 是周六
        self.assertEqual(row[7], 1.0)

    def test_training_rows_do_not_use_future_values(self):
        scope = load_lightgbm()
        values = [float((index % 7) + 1) for index in range(40)]
        dates = [date.fromisoformat(value) for value in dates_from(date(2026, 1, 1), len(values))]
        rows, labels = scope['_training_rows'](values, dates)
        changed = list(values)
        changed[35] = 999.0
        changed_rows, changed_labels = scope['_training_rows'](changed, dates)
        self.assertEqual(rows[:8], changed_rows[:8])
        self.assertNotEqual(rows[8], changed_rows[8])
        self.assertNotEqual(labels[7], changed_labels[7])

    def test_dates_must_match_history(self):
        run = load_lightgbm()['run_request']
        with self.assertRaises(ValueError):
            run({'method': 'LIGHTGBM', 'history': [1] * 30, 'horizon': 3,
                 'trainingWindow': WINDOW, 'dates': dates_from(date(2026, 1, 1), 29)})

    @unittest.skipUnless(HAS_LIGHTGBM, 'lightgbm 未安装')
    def test_single_backtest_failure_keeps_remaining_samples(self):
        scope = load_lightgbm()
        original = scope['_forecast_lightgbm']
        calls = [0]

        def failing(*args):
            calls[0] += 1
            if calls[0] == 2:
                raise RuntimeError('one backtest failed')
            return original(*args)

        scope['_forecast_lightgbm'] = failing
        history = [float(index % 7 + 1) for index in range(44)]
        result = scope['run_request']({
            'method': 'LIGHTGBM', 'history': history, 'horizon': 1,
            'trainingWindow': WINDOW, 'dates': dates_from(date(2026, 1, 1), len(history))})
        self.assertEqual(result['status'], 'COMPLETED')
        self.assertEqual(result['backtest']['status'], 'INSUFFICIENT_DATA')
        self.assertEqual(result['backtest']['sampleCount'], 2)
        self.assertIn('1 个回测起点计算失败', result['backtest']['reason'])

    @unittest.skipUnless(HAS_LIGHTGBM, 'lightgbm 未安装')
    def test_short_history_keeps_forecast_when_backtest_origins_are_insufficient(self):
        run = load_lightgbm()['run_request']
        for length in (29, 30, 37, 44):
            history = [float(index % 7 + 1) for index in range(length)]
            request = {'method': 'LIGHTGBM', 'history': history, 'horizon': 1,
                       'trainingWindow': WINDOW, 'dates': dates_from(date(2026, 1, 1), length)}
            with self.subTest(length=length):
                result = run(request)
                self.assertEqual(result['status'], 'COMPLETED')
                self.assertEqual(len(result['forecast']), 1)
                self.assertIn(result['backtest']['status'], ('COMPLETED', 'INSUFFICIENT_DATA'))
                if length == 44:
                    self.assertEqual(result['backtest']['sampleCount'], 3)

    @unittest.skipUnless(HAS_LIGHTGBM, 'lightgbm 未安装')
    def test_forecast_is_deterministic_with_fixed_seed(self):
        run = load_lightgbm()['run_request']
        history = [float((index % 7) + 1) for index in range(120)]
        request = {'method': 'LIGHTGBM', 'history': history, 'horizon': 7,
                   'trainingWindow': WINDOW, 'dates': dates_from(date(2026, 1, 1), len(history))}
        first = run(request)
        second = run(request)
        self.assertEqual(first['status'], 'COMPLETED')
        self.assertEqual(first['forecast'], second['forecast'])
        self.assertEqual(len(first['forecast']), 7)


if __name__ == '__main__':
    unittest.main()