import base64
import json
import os
from pathlib import Path
import subprocess
import unittest


SCRIPT = Path(__file__).with_name('refresh-demo-data.ps1')


def run_refresh(*arguments, password='test-only', fail_operation=''):
    args = '; '.join(value.removeprefix('-') + ' = $true' for value in arguments)
    command = r'''
$ErrorActionPreference = 'Stop'
$global:operations = [System.Collections.Generic.List[string]]::new()
function global:docker {
    $command = ($args | ForEach-Object { [string]$_ }) -join ' '
    if ($env:DEMO_DB_PASSWORD -and $command.Contains($env:DEMO_DB_PASSWORD)) {
        $global:operations.Add('passwordInArguments')
    }
    if ($command -match 'SELECT MAX') {
        $global:operations.Add('query')
        $global:LASTEXITCODE = 0
        return (Get-Date).AddDays(-2).ToString('yyyy-MM-dd')
    }
    if ($command -match 'DROP DATABASE') { $operation = 'rebuild' }
    elseif ($command -match 'FLUSHDB') { $operation = 'clearRedis' }
    elseif ($command -match '^cp ') { $operation = 'copy' }
    else { $operation = 'docker' }
    $global:operations.Add($operation)
    $global:LASTEXITCODE = if ($operation -eq $env:TEST_FAIL_OPERATION) { 1 } else { 0 }
    if ($operation -eq 'clearRedis') {
        if ($env:TEST_FAIL_OPERATION -eq 'redisErrorReply') { return 'ERR permission denied' }
        return 'OK'
    }
}
function global:python {
    $global:operations.Add('python')
    $global:LASTEXITCODE = 0
}
try {
    $parameters = @{ @ARGS@ }
    & $env:TEST_REFRESH_SCRIPT @parameters
    $result = 'ok'
} catch {
    $result = 'failed'
    [Console]::Error.WriteLine($_.Exception.Message)
}
[Console]::WriteLine('TEST_RESULT:' + (@{ result = $result; operations = @($global:operations) } | ConvertTo-Json -Compress))
'''.replace('@ARGS@', args)
    env = os.environ.copy()
    env.update(TEST_REFRESH_SCRIPT=str(SCRIPT), TEST_FAIL_OPERATION=fail_operation)
    if password is None:
        env.pop('DEMO_DB_PASSWORD', None)
    else:
        env['DEMO_DB_PASSWORD'] = password
    encoded = base64.b64encode(command.encode('utf-16le')).decode('ascii')
    completed = subprocess.run(['pwsh', '-NoProfile', '-EncodedCommand', encoded],
                               env=env, capture_output=True, text=True, encoding='utf-8', check=True)
    line = next(line for line in completed.stdout.splitlines() if line.startswith('TEST_RESULT:'))
    result = json.loads(line.removeprefix('TEST_RESULT:'))
    result['error'] = completed.stderr
    return result


class RefreshDemoDataTest(unittest.TestCase):
    def test_missing_password_stops_before_external_operations(self):
        result = run_refresh(password=None)
        self.assertEqual(result['result'], 'failed')
        self.assertEqual(result['operations'], [])

    def test_rebuild_requires_explicit_flag(self):
        result = run_refresh('-SkipVerify')
        self.assertEqual(result['result'], 'failed')
        self.assertNotIn('rebuild', result['operations'])
        self.assertNotIn('clearRedis', result['operations'])

    def test_rebuild_does_not_clear_redis_without_its_own_flag(self):
        result = run_refresh('-SkipVerify', '-RebuildDatabase')
        self.assertEqual(result['result'], 'ok')
        self.assertIn('rebuild', result['operations'])
        self.assertNotIn('clearRedis', result['operations'])
        self.assertNotIn('passwordInArguments', result['operations'])

    def test_redis_clear_is_explicit(self):
        result = run_refresh('-SkipVerify', '-RebuildDatabase', '-ClearRedis')
        self.assertEqual(result['result'], 'ok')
        self.assertIn('clearRedis', result['operations'])

    def test_copy_failure_stops_before_rebuild(self):
        result = run_refresh('-SkipVerify', '-RebuildDatabase', fail_operation='copy')
        self.assertEqual(result['result'], 'failed')
        self.assertNotIn('rebuild', result['operations'])

    def test_redis_failure_is_reported(self):
        result = run_refresh('-SkipVerify', '-RebuildDatabase', '-ClearRedis', fail_operation='clearRedis')
        self.assertEqual(result['result'], 'failed')

    def test_redis_error_reply_is_reported_even_when_command_exits_zero(self):
        result = run_refresh('-SkipVerify', '-RebuildDatabase', '-ClearRedis', fail_operation='redisErrorReply')
        self.assertEqual(result['result'], 'failed')


if __name__ == '__main__':
    unittest.main()
