import base64
import json
from pathlib import Path
import subprocess
import sys
import unittest


ROOT = Path(__file__).resolve().parents[2] / 'main' / 'resources' / 'forecast'
METHODS = {
    'MOVING_AVERAGE': 'moving_average.py',
    'HOLT': 'holt.py',
    'SEASONAL_NAIVE': 'seasonal_naive.py',
    'CROSTON': 'croston.py',
}
WINDOWS = {'MOVING_AVERAGE': 7, 'HOLT': 90, 'SEASONAL_NAIVE': 7, 'CROSTON': 180}


def load_method(method):
    scope = {'__name__': 'forecast_test'}
    source = (ROOT / 'methods' / METHODS[method]).read_text(encoding='utf-8')
    source += '\n' + (ROOT / 'forecast_common.py').read_text(encoding='utf-8')
    exec(compile(source, '<forecast>', 'exec'), scope)
    return scope['run_request']


class SplitForecastAlgorithmsTest(unittest.TestCase):
    def test_each_fit_and_backtest_use_only_the_method_training_window(self):
        for method, window in [('MOVING_AVERAGE', 7), ('SEASONAL_NAIVE', 7), ('HOLT', 90), ('CROSTON', 180)]:
            scope = {'__name__': 'forecast_test'}
            source = (ROOT / 'methods' / METHODS[method]).read_text(encoding='utf-8')
            source += '\n' + (ROOT / 'forecast_common.py').read_text(encoding='utf-8')
            exec(compile(source, '<forecast>', 'exec'), scope)
            actual_forecast = scope['_forecast']
            lengths = []
            def recording_forecast(values, horizon):
                lengths.append(len(values))
                return actual_forecast(values, horizon)
            scope['_forecast'] = recording_forecast
            result = scope['run_request']({'method': method, 'history': [1] * (window + 44), 'horizon': 30,
                                               'trainingWindow': window})
            with self.subTest(method=method):
                self.assertEqual(result['backtest']['status'], 'COMPLETED')
                self.assertEqual(lengths, [window] * 4)

    def test_each_method_returns_valid_results_for_various_histories(self):
        histories = [[], [0], [1, 2, 3, 4, 5, 6, 7],
                     [0, 2, 0, 4, 0, 8, 0, 1] * 6,
                     list(range(50, 0, -1)), [0.1, 0.2, 0.3, 0.4] * 20]
        for method in METHODS:
            run = load_method(method)
            for history in histories:
                for horizon in (1, 3, 30):
                    request = {'method': method, 'history': history, 'horizon': horizon,
                           'trainingWindow': WINDOWS[method]}
                    with self.subTest(method=method, history=history, horizon=horizon):
                        result = run(request)
                        self.assertEqual(result['method'], method)
                        self.assertIn(result['status'], ('COMPLETED', 'INSUFFICIENT_DATA'))
                        self.assertEqual(len(result['forecast']), horizon if result['status'] == 'COMPLETED' else 0)
                        self.assertTrue(all(value >= 0 for value in result['forecast']))

    def test_mismatched_method_and_invalid_inputs_are_rejected(self):
        for method in METHODS:
            run = load_method(method)
            for request in ({'method': 'UNKNOWN', 'history': [1], 'horizon': 3, 'trainingWindow': 7},
                            {'method': method, 'history': [1, -1], 'horizon': 3, 'trainingWindow': WINDOWS[method]},
                            {'method': method, 'history': [1], 'horizon': 0, 'trainingWindow': WINDOWS[method]}):
                with self.subTest(method=method, request=request), self.assertRaises(ValueError):
                    run(request)

    def test_concatenated_source_runs_in_fresh_python_process(self):
        request = {'method': 'MOVING_AVERAGE', 'history': list(range(1, 15)), 'horizon': 3,
                   'trainingWindow': 7}
        encoded = base64.b64encode(json.dumps(request).encode()).decode()
        source = 'FORECAST_REQUEST_B64 = ' + repr(encoded) + '\n'
        source += (ROOT / 'methods' / METHODS[request['method']]).read_text(encoding='utf-8')
        source += '\n' + (ROOT / 'forecast_common.py').read_text(encoding='utf-8')
        output = subprocess.run([sys.executable, '-X', 'utf8', '-c', source], check=True, capture_output=True, text=True,
                                encoding='utf-8')
        result = json.loads(output.stdout)
        self.assertEqual(result['method'], 'MOVING_AVERAGE')
        self.assertEqual(result['status'], 'COMPLETED')
        self.assertEqual(result['forecast'], [11.0, 11.0, 11.0])


if __name__ == '__main__':
    unittest.main()
