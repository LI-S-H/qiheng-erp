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
        forecast: [{ date: '2026-12-03', quantity: '1.25' }],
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
assert.equal(chartResult.objects[0].forecast[0].quantity, 1.25);
assert.equal(chartResult.objects[1].reason, '历史不足');
assert.equal(chartResult.objects[0].backtest.mae, 3.42);
assert.match(describeForecastBacktest(chartResult.objects[0].backtest, '件'), /过去 3 次模拟.*3\.42 件；整体偏低 0\.61 件/);
assert.match(describeForecastBacktest({ status: 'INSUFFICIENT_DATA', horizon: 30, sampleCount: 1, mae: null, bias: null, reason: '历史不足' }, '件'), /历史不足/);
assert.equal(forecastChartUnit([{ unitName: '', history: [], forecast: [] }, chartResult.objects[0]]), '件');
assert.throws(() => normalizeForecastChartResponse({ ...chartPayload, objects: [{ ...chartPayload.objects[0], forecast: [{ date: '2026-12-03', quantity: null }] }] }), /quantity/);
console.log('FORECAST_CONTRACT_OK: 输入校验、精度、部分成功和缺失值');

const apiSource = fs.readFileSync(path.join(__dirname, '../src/modules/dashboard/forecast-api.ts'), 'utf8');
const apiOutput = ts.transpileModule(apiSource, { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 } }).outputText;
const apiModule = { exports: {} };
let requestConfig;
const mockRequire = name => name === '@/api/http' ? { http: { post: async (_url, _data, config) => {
  requestConfig = config;
  return { data: { data: { tasks: objects.map((item, index) => ({ ...item, taskId: String(index + 1) })) } } };
}, get: async url => {
  const index = Number(url.split('/').pop()) - 1;
  return { data: { data: index === 0 ? { status: 'COMPLETED', result: { ...chartPayload, objects: [chartPayload.objects[index]] } } : { status: 'FAILED', message: '计算失败' } } };
} } } : loaded.exports;
new Function('exports', 'require', 'module', apiOutput)(apiModule.exports, mockRequire, apiModule);
apiModule.exports.getDashboardForecast({ objects, method: 'MOVING_AVERAGE', forecastPeriods: 30, forceRefresh: false }).then(result => {
  assert.equal(requestConfig.skipPageLoading, true);
  assert.equal(requestConfig.suppressErrorToast, true);
  assert.equal(result.objects[0].forecast[0].quantity, 1.25);
  assert.equal(result.objects[1].reason, '计算失败', '单个失败不应丢弃其他对象');
  assert.equal(result.dataCutoff, '2026-12-02');
  console.log('FORECAST_REQUEST_OK: 异步任务和部分失败');
}).catch(error => { console.error(error); process.exitCode = 1; });

async function testTaskLifecycle() {
  let now = 0, polls = 0;
  const module = { exports: {} };
  const mockHttp = { http: {
    post: async () => ({ data: { data: { tasks: [{ ...objects[0], taskId: 'task-1' }] } } }),
    get: async () => {
      polls++;
      return { data: { data: polls === 1 ? { status: 'PENDING' } : polls === 2 ? { status: 'RUNNING' }
        : { status: 'COMPLETED', result: { ...chartPayload, objects: [chartPayload.objects[0]] } } } };
    },
  } };
  new Function('exports', 'require', 'module', 'Date', 'setTimeout', apiOutput)(module.exports, name => name === '@/api/http' ? mockHttp : loaded.exports, module,
    { now: () => now }, (callback, delay) => { now += delay; callback(); });
  const request = { objects: [objects[0]], method: 'NAIVE', forecastPeriods: 7, forceRefresh: false };
  const success = await module.exports.getDashboardForecast(request);
  assert.equal(polls, 3, '进行中的任务应继续查询至完成');
  assert.equal(now, 4000, '每次轮询相隔 2 秒');
  assert.equal(success.status, 'COMPLETED');

  mockHttp.http.get = async () => ({ data: { data: { status: 'FAILED', message: '任务失败' } } });
  const failed = await module.exports.getDashboardForecast(request);
  assert.equal(failed.status, 'FAILED', '所有对象失败不得标记为部分成功');
  assert.equal(failed.objects[0].reason, '任务失败');

  now = 0;
  mockHttp.http.post = async () => { now = 449000; return { data: { data: { tasks: [{ ...objects[0], taskId: 'task-2' }] } } }; };
  mockHttp.http.get = async (_url, config) => {
    assert(config.timeout <= 1000, '最后一次查询的超时不能超过总剩余时间');
    now += config.timeout;
    return { data: { data: { status: 'RUNNING' } } };
  };
  const timeout = await module.exports.getDashboardForecast(request);
  assert.equal(now, 450000, '总等待时间应包括创建任务及最后一次查询');
  assert.equal(timeout.status, 'FAILED');
  assert.match(timeout.objects[0].reason, /超时/);
  console.log('FORECAST_LIFECYCLE_OK: 进行中、全部失败和等待总时限');
}
testTaskLifecycle().catch(error => { console.error(error); process.exitCode = 1; });
