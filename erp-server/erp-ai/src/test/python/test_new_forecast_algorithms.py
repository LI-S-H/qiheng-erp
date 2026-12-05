from pathlib import Path
import unittest


ROOT = Path(__file__).resolve().parents[2] / 'main' / 'resources' / 'forecast'
WINDOWS = {'HOLT_WINTERS': 120, 'TSB': 180}


def load_algorithm(method):
    scope = {'__name__': 'forecast_test'}
    code = (ROOT / 'methods' / (method.lower() + '.py')).read_text(encoding='utf-8')
    code += '\n' + (ROOT / 'forecast_common.py').read_text(encoding='utf-8')
    exec(compile(code, '<forecast>', 'exec'), scope)
    return scope


class NewForecastAlgorithmsTest(unittest.TestCase):
    def run_method(self, method, values, horizon=3):
        return load_algorithm(method)['run_request'](
            {'method': method, 'history': values, 'horizon': horizon, 'trainingWindow': WINDOWS[method]})

    def test_holt_winters_repeats_stable_weekly_pattern(self):
        result = self.run_method('HOLT_WINTERS', list(range(1, 8)) * 4, 10)
        self.assertEqual(result['forecast'], [1, 2, 3, 4, 5, 6, 7, 1, 2, 3])
        self.assertEqual(result['status'], 'COMPLETED')

    def test_holt_winters_matches_reference_with_trend_and_seasonality(self):
        # statsmodels Holt-Winters 加法模型：指定相同初始状态和固定平滑系数，不优化参数。
        values = [14, 18, 21, 19, 20, 25, 23, 16, 19, 23, 21, 22, 27, 24,
                  18, 21, 24, 23, 25, 28, 27, 17, 22, 26, 22, 27, 29, 28]
        result = self.run_method('HOLT_WINTERS', values, 6)
        self.assertEqual(result['forecast'], [19.65, 23.66, 27.09, 24.89, 27.03, 30.99])

    def test_holt_winters_requires_28_days(self):
        self.assertEqual(self.run_method('HOLT_WINTERS', [3] * 27)['status'], 'INSUFFICIENT_DATA')
        self.assertEqual(self.run_method('HOLT_WINTERS', [3] * 28)['forecast'], [3, 3, 3])

    def test_holt_winters_clips_negative_predictions(self):
        result = self.run_method('HOLT_WINTERS', list(range(30, 2, -1)), 90)
        self.assertTrue(all(value >= 0 for value in result['forecast']))
        self.assertIn(0.0, result['forecast'])
        self.assertIn('负数预测截断为零', result['limitations'])

    def test_tsb_manual_probability_update_and_demand_size(self):
        # 前 14 天有 4 次销量 10，概率 4/14、销量量级 10；接着 14 天无销量。
        # 结果为 10 * (4/14) * 0.8**14 = 0.12566...，四舍五入为 0.13。
        result = self.run_method('TSB', [10] * 4 + [0] * 24, 2)
        self.assertEqual(result['forecast'], [0.13, 0.13])
        self.assertEqual(result['status'], 'COMPLETED')

    def test_tsb_initial_zero_period_does_not_use_future_values(self):
        # 初始概率为 0；连续四天有销量后 p = 1 - 0.8**4，之后 10 天无销量。
        # 需求量从首个非零值 10 初始化，最终 10 * (1 - 0.8**4) * 0.8**10 = 0.6339...。
        result = self.run_method('TSB', [0] * 14 + [10] * 4 + [0] * 10, 2)
        self.assertEqual(result['forecast'], [0.63, 0.63])

    def test_tsb_checks_days_and_nonzero_events_independently(self):
        self.assertEqual(self.run_method('TSB', [1] * 27)['status'], 'INSUFFICIENT_DATA')
        self.assertEqual(self.run_method('TSB', [1] * 3 + [0] * 25)['status'], 'INSUFFICIENT_DATA')
        self.assertEqual(self.run_method('TSB', [1] * 4 + [0] * 24)['status'], 'COMPLETED')
        self.assertEqual(self.run_method('TSB', [0] * 28)['forecast'], [])

    def test_backtest_has_only_history_before_each_origin(self):
        for method, window in [('HOLT_WINTERS', 120), ('TSB', 180)]:
            scope = load_algorithm(method)
            history = list(range(1, window + 45))
            captured = []
            original = scope['_forecast']
            def recording(values, horizon):
                captured.append(list(values))
                return original(values, horizon)
            scope['_forecast'] = recording
            result = scope['run_request']({'method': method, 'history': history, 'horizon': 30,
                                           'trainingWindow': window})
            with self.subTest(method=method):
                self.assertEqual(result['backtest']['status'], 'COMPLETED')
                self.assertEqual(captured[0], history[-window:])
                for index, offset in enumerate((0, 7, 14), 1):
                    origin = len(history) - 30 - offset
                    self.assertEqual(captured[index], history[max(0, origin - window):origin])

    def test_forecast_without_enough_history_for_backtest(self):
        for method in ('HOLT_WINTERS', 'TSB'):
            result = self.run_method(method, [1] * 28, 30)
            with self.subTest(method=method):
                self.assertEqual(result['status'], 'COMPLETED')
                self.assertEqual(result['backtest']['status'], 'INSUFFICIENT_DATA')
                self.assertIsNone(result['backtest']['mae'])

    def test_supported_horizons_and_invalid_inputs(self):
        for method in ('HOLT_WINTERS', 'TSB'):
            for horizon in (1, 30, 90):
                result = self.run_method(method, [1] * 90, horizon)
                with self.subTest(method=method, horizon=horizon):
                    self.assertEqual(len(result['forecast']), horizon)
                    self.assertTrue(all(value >= 0 for value in result['forecast']))
            for horizon in (0, 91):
                with self.subTest(method=method, horizon=horizon), self.assertRaises(ValueError):
                    self.run_method(method, [1] * 30, horizon)
            with self.subTest(method=method), self.assertRaises(ValueError):
                self.run_method(method, [1] * 29 + [-1])


if __name__ == '__main__':
    unittest.main()
