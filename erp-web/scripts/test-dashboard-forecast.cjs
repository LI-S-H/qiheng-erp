const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const ts = require('typescript');

const source = fs.readFileSync(path.join(__dirname, '../src/modules/dashboard/forecast-contract.ts'), 'utf8');
const output = ts.transpileModule(source, { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 } }).outputText;
const loaded = { exports: {} };
new Function('exports', 'require', 'module', output)(loaded.exports, require, loaded);
const { buildForecastRequest, normalizeForecastResponse, normalizeForecastChartResponse, forecastUnitsComparable, forecastChartUnit, describeForecastBacktest } = loaded.exports;

const objects = [
  { productId: '1900000000000000101', warehouseScope: 'SPECIFIC', warehouseId: '1900000000000000201' },
  { productId: '1900000000000000101', warehouseScope: 'ALL', warehouseId: null },
];
assert.deepEqual(buildForecastRequest(objects, 'MOVING_AVERAGE', 30), { objects, method: 'MOVING_AVERAGE', forecastPeriods: 30, forceRefresh: false });
assert.deepEqual(buildForecastRequest(objects, 'MOVING_AVERAGE', 30, true), { objects, method: 'MOVING_AVERAGE', forecastPeriods: 30, forceRefresh: true });
for (const method of ['HOLT_WINTERS', 'TSB', 'LIGHTGBM']) {
  assert.deepEqual(buildForecastRequest(objects, method, 30), { objects, method, forecastPeriods: 30, forceRefresh: false });
}
assert.throws(() => buildForecastRequest([], 'MOVING_AVERAGE', 7), /至少选择/);
assert.throws(() => buildForecastRequest([...objects, objects[0], objects[1]], 'MOVING_AVERAGE', 7), /最多/);
assert.throws(() => buildForecastRequest([objects[0], objects[0]], 'MOVING_AVERAGE', 7), /重复/);
assert.throws(() => buildForecastRequest(objects, 'MOVING_AVERAGE', 0), /1.*90/);
assert.throws(() => buildForecastRequest(objects, 'MOVING_AVERAGE', 91), /1.*90/);
assert.throws(() => buildForecastRequest([{ productId: '123', warehouseScope: 'SPECIFIC' }], 'MOVING_AVERAGE', 7), /仓库/);
assert.throws(() => buildForecastRequest([{ productId: '123', warehouseScope: 'ALL', warehouseId: '456' }], 'MOVING_AVERAGE', 7), /仓库/);
assert.throws(() => buildForecastRequest(objects, 'NAIVE', 7), /有效预测方法/);

const payload = {
  status: 'PARTIAL', dataCutoff: '2026-12-02', calculatedAt: '2026-12-03T10:00:00+08:00', objects: [
    { ...objects[0], productName: '商品甲', warehouseName: 'A仓', warehouseStatus: 1, unitName: '件', status: 'COMPLETED',
      history: [{ date: '2026-12-01', quantity: '0' }], methods: [{ method: 'MOVING_AVERAGE', status: 'COMPLETED',
        forecast: [{ date: '2026-12-03', quantity: '1.25', lower: '0.80', upper: '1.70' }],
        backtest: { status: 'INSUFFICIENT_DATA', horizon: 30, sampleCount: 0, mae: null, bias: null, reason: '样本不足' }, limitations: [], calculatedAt: '2026-12-03T09:00:00+08:00' }], limitations: [] },
    { ...objects[1], warehouseId: null, productName: '商品甲', warehouseName: '全部仓库', warehouseStatus: null, unitName: '件',
      status: 'INSUFFICIENT_DATA', history: [], methods: [], limitations: ['历史不足'] },
  ],
};
const result = normalizeForecastResponse(payload);
for (const method of ['HOLT_WINTERS', 'TSB', 'LIGHTGBM']) {
  const next = structuredClone(payload);
  next.objects[0].methods[0].method = method;
  assert.equal(normalizeForecastResponse(next).objects[0].methods[0].method, method);
}
assert.equal(result.objects[0].productId, objects[0].productId, '大整数 ID 必须保留原始字符串');
assert.equal(result.objects[0].history[0].quantity, 0, '真实零值不能被当成缺失');
assert.equal(result.objects[0].methods[0].forecast[0].quantity, 1.25);
assert.equal(result.objects[0].methods[0].forecast[0].lower, 0.8);
assert.equal(result.objects[0].methods[0].forecast[0].upper, 1.7);
assert.equal(result.objects[0].history[0].lower, null, '历史点没有预测区间');
assert.equal(result.objects[0].history[0].upper, null, '历史点没有预测区间');
assert.equal('algorithmVersion' in result.objects[0].methods[0], false);
assert.equal('parameters' in result.objects[0].methods[0], false);
assert.equal(result.objects[0].methods[0].calculatedAt, '2026-12-03T09:00:00+08:00');
assert.equal(result.calculatedAt, '2026-12-03T10:00:00+08:00');
assert.equal(forecastUnitsComparable(['件', '件']), true);
assert.equal(forecastUnitsComparable(['件', '箱']), false);
assert.equal(result.objects[1].status, 'INSUFFICIENT_DATA');
assert.deepEqual(result.objects[1].limitations, ['历史不足']);
assert.throws(() => normalizeForecastResponse({ ...payload, objects: [{ ...payload.objects[0], history: [{ date: '2026-12-01', quantity: null }] }] }), /quantity/);
const chartPayload = { status: 'PARTIAL', dataCutoff: '2026-12-02', objects: payload.objects.map((item, index) => ({
  ...item, forecast: index ? [] : item.methods[0].forecast, backtest: index ? null : { status: 'COMPLETED', horizon: 30, sampleCount: 3, mae: 3.42, bias: -0.61, reason: null }, reason: index ? '历史不足' : null,
})) };
delete chartPayload.objects[0].methods;
delete chartPayload.objects[1].methods;
const chartResult = normalizeForecastChartResponse(chartPayload);
const resultPayload = { status: 'PARTIAL', dataCutoff: chartPayload.dataCutoff,
  forecastResults: chartPayload.objects.map(item => ({ ...item, method: 'MOVING_AVERAGE' })) };
const resultResponse = loaded.exports.normalizeForecastResultResponse(resultPayload);
assert.equal(resultResponse.objects[0].forecast[0].quantity, 1.25);
assert.equal(resultResponse.objects[0].method, 'MOVING_AVERAGE');
assert.equal(resultResponse.objects[1].reason, '历史不足');
assert.equal(loaded.exports.normalizeForecastResultResponse({ ...resultPayload, status: 'FAILED', forecastResults: [resultPayload.forecastResults[1]] }).dataCutoff, chartPayload.dataCutoff);
assert.throws(() => loaded.exports.normalizeForecastResultResponse({ ...resultPayload, forecastResults: null }), /forecastResults/);
assert.equal(chartResult.objects[0].forecast[0].quantity, 1.25);
assert.equal(chartResult.objects[0].forecast[0].lower, 0.8);
assert.equal(chartResult.objects[0].forecast[0].upper, 1.7);
const noInterval = normalizeForecastChartResponse({ ...chartPayload,
  objects: [{ ...chartPayload.objects[0], forecast: [{ date: '2026-12-03', quantity: 1.25 }] }] });
assert.equal(noInterval.objects[0].forecast[0].lower, null, '缺少区间时返回 null');
assert.equal(noInterval.objects[0].forecast[0].upper, null, '缺少区间时返回 null');
assert.equal(chartResult.objects[1].reason, '历史不足');
assert.equal(chartResult.objects[0].backtest.mae, 3.42);
assert.match(describeForecastBacktest(chartResult.objects[0].backtest, '件'), /过去 3 次模拟.*3\.42 件；整体偏低 0\.61 件/);
assert.match(describeForecastBacktest({ status: 'INSUFFICIENT_DATA', horizon: 30, sampleCount: 1, mae: null, bias: null, reason: '历史不足' }, '件'), /历史不足/);
assert.equal(forecastChartUnit([{ unitName: '', history: [], forecast: [] }, chartResult.objects[0]]), '件');
assert.throws(() => normalizeForecastChartResponse({ ...chartPayload, objects: [{ ...chartPayload.objects[0], forecast: [{ date: '2026-12-03', quantity: null }] }] }), /quantity/);
console.log('FORECAST_CONTRACT_OK: 输入校验、精度、部分成功和缺失值');

const apiSource = fs.readFileSync(path.join(__dirname, '../src/modules/dashboard/forecast-api.ts'), 'utf8');
const apiOutput = ts.transpileModule(apiSource, { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 } }).outputText;
async function testResult() {
  const module = { exports: {} };
  let submitted, posts = 0, badMethod = false;
  const mockHttp = { http: {
    post: async (url, data, config) => {
      assert.equal(url, '/dashboard/forecast/results');
      assert.equal(config.signal, signal);
      assert.equal(config.timeout, 660000);
      posts++; submitted = data;
      const forecastResults = resultPayload.forecastResults.map(item => ({ ...item, method: badMethod ? 'HOLT' : item.method }));
      return { data: { data: { ...resultPayload, forecastResults } } };
    },
  } };
  new Function('exports', 'require', 'module', apiOutput)(module.exports, name => name === '@/api/http' ? mockHttp : loaded.exports, module);
  const request = buildForecastRequest(objects, 'MOVING_AVERAGE', 30);
  const signal = new AbortController().signal;
  const response = await module.exports.getDashboardForecast(request, () => true, signal);
  assert.equal(posts, 1);
  assert.deepEqual(submitted.forecastItems, objects.map(item => ({ ...item, method: 'MOVING_AVERAGE' })));
  assert.equal(submitted.forceRefresh, false);
  assert.equal(response.objects[1].reason, '历史不足');
  badMethod = true;
  await assert.rejects(() => module.exports.getDashboardForecast(request, () => true, signal), /方法/);
  console.log('FORECAST_RESULT_OK: 单次提交、等待、方法校验和部分失败');
}
testResult().catch(error => { console.error(error); process.exitCode = 1; });
