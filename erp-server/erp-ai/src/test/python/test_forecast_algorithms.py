from pathlib import Path
import unittest


ROOT = Path(__file__).resolve().parents[2] / 'main' / 'resources' / 'forecast'
WINDOWS = {
    'MOVING_AVERAGE': 7, 'SEASONAL_NAIVE': 7, 'HOLT': 90,
    'CROSTON': 180, 'HOLT_WINTERS': 120, 'TSB': 180,
}


def load_method(method):
    scope = {'__name__': 'forecast_test'}
    source = (ROOT / 'methods' / (method.lower() + '.py')).read_text(encoding='utf-8')
    source += '\n' + (ROOT / 'forecast_common.py').read_text(encoding='utf-8')
    exec(compile(source, '<forecast>', 'exec'), scope)
    return scope['run_request']


class ForecastAlgorithmsTest(unittest.TestCase):
    def run_method(self, method, history, horizon=3):
        return load_method(method)({'method': method, 'history': history, 'horizon': horizon,
                                    'trainingWindow': WINDOWS[method]})

    def test_moving_average_uses_fixed_last_seven_day_mean(self):
        result = self.run_method('MOVING_AVERAGE', [1, 2, 3, 4, 5, 6, 7], 4)
        self.assertEqual(result['forecast'], [4, 4, 4, 4])
        self.assertEqual(result['parameters']['window'], 7)

    def test_seasonal_naive_repeats_last_complete_week(self):
        result = self.run_method('SEASONAL_NAIVE', [1, 2, 3, 4, 5, 6, 7], 10)
        self.assertEqual(result['forecast'], [1, 2, 3, 4, 5, 6, 7, 1, 2, 3])

    def test_holt_constant_series_stays_constant(self):
        result = self.run_method('HOLT', [5] * 8)
        self.assertEqual(result['forecast'], [5, 5, 5])
        self.assertNotIn('负数预测截断为零', result['limitations'])

    def test_holt_linear_growth_extrapolates_level_and_trend(self):
        # 初始水平为 1、趋势为 1；每个观测恰好符合上一期预测，平滑后趋势保持为 1。
        result = self.run_method('HOLT', list(range(1, 9)), 2)
        self.assertEqual(result['forecast'], [9.0, 10.0])

    def test_holt_reports_only_actual_negative_clipping(self):
        result = self.run_method('HOLT', [10, 9, 8, 7, 6, 5, 4, 3], 7)
        self.assertEqual(result['forecast'][-1], 0)
        self.assertIn('负数预测截断为零', result['limitations'])

    def test_croston_has_constant_nonnegative_values(self):
        result = self.run_method('CROSTON', [0, 2, 0, 2, 0, 2, 0, 2])
        self.assertEqual(result['status'], 'COMPLETED')
        self.assertAlmostEqual(result['forecast'][0], 1.0)
        self.assertEqual(result['forecast'], [result['forecast'][0]] * 3)

    def test_croston_smooths_varying_demands_and_intervals(self):
        # 非零销量 2、4、2、6，间隔 2、3、2；按 0.2 平滑得到量 3.056、间隔 2.16。
        # 3.056 / 2.16 = 1.4148...，结果保留两位得到 1.41。
        result = self.run_method('CROSTON', [2, 0, 4, 0, 0, 2, 0, 6], 2)
        self.assertEqual(result['forecast'], [1.41, 1.41])

    def test_forecast_rounds_to_two_decimal_places_after_calculation(self):
        result = self.run_method('MOVING_AVERAGE', [0, 0, 0, 0, 0, 0, 1], 2)
        self.assertEqual(result['forecast'], [0.14, 0.14])
        self.assertEqual(result['algorithmVersion'], 'forecast-v5')

    def test_insufficient_data_is_per_method_and_not_zero_filled(self):
        result = self.run_method('CROSTON', [0, 0, 3])
        self.assertEqual(result['status'], 'INSUFFICIENT_DATA')
        self.assertEqual(result['forecast'], [])
        self.assertTrue(result['limitations'])

    def test_backtest_uses_requested_horizon_and_does_not_use_future(self):
        result = self.run_method('MOVING_AVERAGE', list(range(1, 35)), 3)
        self.assertEqual(result['backtest']['status'], 'COMPLETED')
        self.assertEqual(result['backtest']['horizon'], 3)
        self.assertEqual(result['backtest']['sampleCount'], 3)
        self.assertAlmostEqual(result['backtest']['mae'], 5.0)
        self.assertAlmostEqual(result['backtest']['bias'], -5.0)
        self.assertEqual(len(result['backtest']['residualStd']), 3)
        self.assertTrue(all(value is not None for value in result['backtest']['residualStd']))

    def test_insufficient_backtest_is_not_fabricated(self):
        result = self.run_method('MOVING_AVERAGE', [1] * 7, 30)
        self.assertEqual(result['status'], 'COMPLETED')
        self.assertEqual(result['backtest']['status'], 'INSUFFICIENT_DATA')
        self.assertIsNone(result['backtest']['mae'])
        self.assertIsNone(result['backtest']['residualStd'])

    def test_invalid_and_negative_input_is_rejected(self):
        for payload in (
            {'method': 'MOVING_AVERAGE', 'history': [1, -1], 'horizon': 3, 'trainingWindow': 7},
            {'method': 'MOVING_AVERAGE', 'history': [1], 'horizon': 0, 'trainingWindow': 7},
            {'method': 'UNKNOWN', 'history': [1], 'horizon': 3, 'trainingWindow': 7},
        ):
            with self.subTest(payload=payload), self.assertRaises(ValueError):
                load_method('MOVING_AVERAGE')(payload)


if __name__ == '__main__':
    unittest.main()
