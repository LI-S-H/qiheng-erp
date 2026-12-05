import base64
import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import unittest


ROOT = Path(__file__).resolve().parents[2] / 'main' / 'resources' / 'forecast'
SPEC = importlib.util.spec_from_file_location('legacy_forecast', ROOT / 'forecast_algorithms.py')
legacy = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(legacy)
METHODS = {
    'NAIVE': 'naive.py',
    'MOVING_AVERAGE': 'moving_average.py',
    'HOLT': 'holt.py',
    'SEASONAL_NAIVE': 'seasonal_naive.py',
    'CROSTON': 'croston.py',
}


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
            result = scope['run_request']({'method': method, 'history': [1] * (window + 44), 'horizon': 30})
            with self.subTest(method=method):
                self.assertEqual(result['backtest']['status'], 'COMPLETED')
                self.assertEqual(lengths, [window] * 4)

    def test_each_method_matches_existing_results_for_various_histories(self):
        histories = [[], [0], [1, 2, 3, 4, 5, 6, 7],
                     [0, 2, 0, 4, 0, 8, 0, 1] * 6,
                     list(range(50, 0, -1)), [0.1, 0.2, 0.3, 0.4] * 20]
        for method in METHODS:
            run = load_method(method)
            for history in histories:
                for horizon in (1, 3, 30):
                    request = {'method': method, 'history': history, 'horizon': horizon}
                    with self.subTest(method=method, history=history, horizon=horizon):
                        expected = legacy.run_request(request)
                        expected['algorithmVersion'] = 'forecast-v3'
                        self.assertEqual(expected, run(request))

    def test_mismatched_method_and_invalid_inputs_are_rejected(self):
        for method in METHODS:
            run = load_method(method)
            for request in ({'method': 'UNKNOWN', 'history': [1], 'horizon': 3},
                            {'method': method, 'history': [1, -1], 'horizon': 3},
                            {'method': method, 'history': [1], 'horizon': 0}):
                with self.subTest(method=method, request=request), self.assertRaises(ValueError):
                    run(request)

    def test_concatenated_source_runs_in_fresh_python_process(self):
        request = {'method': 'MOVING_AVERAGE', 'history': list(range(1, 15)), 'horizon': 3}
        encoded = base64.b64encode(json.dumps(request).encode()).decode()
        source = 'FORECAST_REQUEST_B64 = ' + repr(encoded) + '\n'
        source += (ROOT / 'methods' / METHODS[request['method']]).read_text(encoding='utf-8')
        source += '\n' + (ROOT / 'forecast_common.py').read_text(encoding='utf-8')
        output = subprocess.run([sys.executable, '-X', 'utf8', '-c', source], check=True, capture_output=True, text=True,
                                encoding='utf-8')
        expected = legacy.run_request(request)
        expected['algorithmVersion'] = 'forecast-v3'
        self.assertEqual(expected, json.loads(output.stdout))


if __name__ == '__main__':
    unittest.main()
