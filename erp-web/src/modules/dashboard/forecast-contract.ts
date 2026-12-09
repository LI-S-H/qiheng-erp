/** 工作台的预测对象使用真实 ID 字符串，避免 BIGINT 精度丢失。 */
export interface ForecastObjectRequest {
  productId: string;
  warehouseScope: 'ALL' | 'SPECIFIC';
  warehouseId?: string | null;
}

export type ForecastMethod = 'MOVING_AVERAGE' | 'HOLT' | 'SEASONAL_NAIVE' | 'CROSTON' | 'HOLT_WINTERS' | 'TSB' | 'LIGHTGBM';
export interface ForecastRequest { objects: ForecastObjectRequest[]; method: ForecastMethod; forecastPeriods: number; forceRefresh: boolean }
export interface ForecastPoint {
  date: string;
  quantity: number;
  /** 95% 近似区间下界；历史点或区间不可用时为 null。 */
  lower: number | null;
  /** 95% 近似区间上界；历史点或区间不可用时为 null。 */
  upper: number | null;
}
export interface ForecastBacktest { status: string; horizon: number | null; sampleCount: number | null; mae: number | null; bias: number | null; reason: string | null }
export interface ForecastMethodResult {
  method: ForecastMethod; status: string;
  forecast: ForecastPoint[]; backtest: ForecastBacktest | null; limitations: string[]; calculatedAt: string | null;
}
export interface ForecastObjectResult {
  productId: string; productName: string; warehouseScope: 'ALL' | 'SPECIFIC'; warehouseId: string | null;
  warehouseName: string | null; warehouseStatus: number | null; unitName: string; status: string;
  history: ForecastPoint[]; methods: ForecastMethodResult[]; limitations: string[];
}
export interface ForecastResponse { status: string; dataCutoff: string; calculatedAt: string | null; objects: ForecastObjectResult[] }
export interface ForecastChartObject {
  productId: string; productName: string; warehouseScope: 'ALL' | 'SPECIFIC'; warehouseId: string | null;
  warehouseName: string | null; warehouseStatus: number | null; unitName: string; status: string;
  history: ForecastPoint[]; forecast: ForecastPoint[]; backtest: ForecastBacktest | null; reason: string | null;
  /** 仅统一结果接口携带：该对象使用的预测算法。 */
  method?: ForecastMethod;
}
export interface ForecastChartResponse { status: string; dataCutoff: string; objects: ForecastChartObject[] }

const methods: ForecastMethod[] = ['MOVING_AVERAGE', 'HOLT', 'SEASONAL_NAIVE', 'CROSTON', 'HOLT_WINTERS', 'TSB', 'LIGHTGBM'];
const isId = (value: unknown): value is string => typeof value === 'string' && /^[1-9]\d*$/.test(value);

/** 只有数量单位一致时才绘制共用纵轴；空单位不参与数值比较。 */
export function forecastUnitsComparable(units: string[]): boolean {
  return units.every(unit => Boolean(unit.trim())) && new Set(units).size <= 1;
}

/** 首个有数据的对象决定共用坐标轴单位。 */
export function forecastChartUnit(objects: Pick<ForecastChartObject, 'unitName' | 'history' | 'forecast'>[]): string {
  return objects.find(item => item.history.length || item.forecast.length)?.unitName ?? '';
}

/** 只提交当前用户选定的业务参数；空仓库只表示全部仓库。 */
export function buildForecastRequest(objects: ForecastObjectRequest[], method: ForecastMethod, forecastPeriods: number, forceRefresh = false): ForecastRequest {
  if (!objects.length) throw new Error('请至少选择一个商品和仓库范围');
  if (objects.length > 3) throw new Error('最多对比 3 个对象');
  if (!Number.isInteger(forecastPeriods) || forecastPeriods < 1 || forecastPeriods > 90) throw new Error('预测天数须为 1 至 90 的整数');
  if (!methods.includes(method)) throw new Error('请选择有效预测方法');
  const keys = new Set<string>();
  const checked = objects.map(item => {
    if (!isId(item.productId)) throw new Error('请选择有效商品');
    if (item.warehouseScope !== 'ALL' && item.warehouseScope !== 'SPECIFIC') throw new Error('请选择有效仓库范围');
    if (item.warehouseScope === 'SPECIFIC' && !isId(item.warehouseId)) throw new Error('请选择有效仓库');
    if (item.warehouseScope === 'ALL' && item.warehouseId != null) throw new Error('全部仓库不能指定仓库');
    const key = `${item.productId}:${item.warehouseScope}:${item.warehouseId || ''}`;
    if (keys.has(key)) throw new Error('不能重复添加相同商品和仓库');
    keys.add(key);
    return item.warehouseScope === 'ALL' ? { productId: item.productId, warehouseScope: 'ALL' as const, warehouseId: null }
      : { productId: item.productId, warehouseScope: 'SPECIFIC' as const, warehouseId: item.warehouseId };
  });
  return { objects: checked, method, forecastPeriods, forceRefresh };
}

function object(value: unknown, label: string): Record<string, unknown> {
  if (!value || typeof value !== 'object' || Array.isArray(value)) throw new Error(`预测数据 ${label} 无效`);
  return value as Record<string, unknown>;
}
function text(value: unknown, label: string): string {
  if (typeof value !== 'string' || !value.trim()) throw new Error(`预测数据 ${label} 无效`);
  return value;
}
function number(value: unknown, label: string): number {
  if (value === null || value === undefined || value === '' || typeof value === 'boolean') throw new Error(`预测数据 ${label} 无效`);
  const result = Number(value);
  if (!Number.isFinite(result)) throw new Error(`预测数据 ${label} 无效`);
  return result;
}
function list(value: unknown, label: string): unknown[] {
  if (!Array.isArray(value)) throw new Error(`预测数据 ${label} 无效`);
  return value;
}
function limitations(value: unknown): string[] {
  return list(value, 'limitations').map(item => text(item, 'limitations'));
}
function points(value: unknown): ForecastPoint[] {
  return list(value, 'points').map(item => {
    const point = object(item, 'point');
    return {
      date: text(point.date, 'date'),
      quantity: number(point.quantity, 'quantity'),
      lower: optionalNumber(point.lower, 'lower'),
      upper: optionalNumber(point.upper, 'upper'),
    };
  });
}
function optionalNumber(value: unknown, label: string): number | null {
  return value === null || value === undefined ? null : number(value, label);
}

function normalizeBacktest(value: unknown): ForecastBacktest | null {
  if (value == null) return null;
  const raw = object(value, 'backtest');
  return { status: text(raw.status, 'backtest.status'), horizon: optionalNumber(raw.horizon, 'backtest.horizon'),
    sampleCount: optionalNumber(raw.sampleCount, 'backtest.sampleCount'), mae: optionalNumber(raw.mae, 'backtest.mae'),
    bias: optionalNumber(raw.bias, 'backtest.bias'), reason: raw.reason == null ? null : text(raw.reason, 'backtest.reason') };
}

/** 用日均误差说明历史验证；不将历史表现解读为未来保证。 */
export function describeForecastBacktest(backtest: ForecastBacktest | null, unit: string): string {
  if (!backtest) return '暂无历史验证结果';
  if (backtest.status !== 'COMPLETED' || backtest.mae === null) return `暂无法完成历史验证：${backtest.reason || '历史数据不足'}`;
  const count = backtest.sampleCount === null ? '' : `过去 ${backtest.sampleCount} 次模拟，`;
  const bias = backtest.bias;
  let biasText = '';
  if (bias !== null && Number.isFinite(bias)) {
    const amount = Math.abs(bias).toFixed(2);
    biasText = Math.abs(bias) < 0.005 ? '；整体基本无偏' : `；整体${bias > 0 ? '偏高' : '偏低'} ${amount}${unit ? ` ${unit}` : ''}`;
  }
  return `${count}平均每天相差 ${backtest.mae.toFixed(2)}${unit ? ` ${unit}` : ''}${biasText}。`;
}

/** 图表契约只包含日期、数量及失败原因；缺失值不能转换为零。 */
export function normalizeForecastChartResponse(value: unknown): ForecastChartResponse {
  const raw = object(value, 'response');
  return { status: text(raw.status, 'status'), dataCutoff: text(raw.dataCutoff, 'dataCutoff'),
    objects: list(raw.objects, 'objects').map(entry => {
      const item = object(entry, 'object');
      if (!isId(item.productId)) throw new Error('预测数据 productId 无效');
      if (item.warehouseScope !== 'ALL' && item.warehouseScope !== 'SPECIFIC') throw new Error('预测数据 warehouseScope 无效');
      const warehouseId = item.warehouseId == null ? null : text(item.warehouseId, 'warehouseId');
      if (item.warehouseScope === 'SPECIFIC' && !isId(warehouseId)) throw new Error('预测数据 warehouseId 无效');
      return { productId: item.productId, productName: typeof item.productName === 'string' ? item.productName : '',
        warehouseScope: item.warehouseScope, warehouseId, warehouseName: item.warehouseName == null ? null : text(item.warehouseName, 'warehouseName'),
        warehouseStatus: item.warehouseStatus == null ? null : number(item.warehouseStatus, 'warehouseStatus'),
        unitName: typeof item.unitName === 'string' ? item.unitName : '', status: text(item.status, 'object.status'),
        history: points(item.history), forecast: points(item.forecast), backtest: normalizeBacktest(item.backtest), reason: item.reason == null ? null : text(item.reason, 'reason') };
    }) };
}

/** 统一结果每项对应一个“对象 + 方法”；工作台只选择一个方法，转换为现有图表结构。 */
export function normalizeForecastResultResponse(value: unknown): ForecastChartResponse {
  const raw = object(value, 'response');
  const entries = list(raw.forecastResults, 'forecastResults');
  const usedMethods = entries.map(entry => {
    const item = object(entry, 'forecastResult');
    const method = text(item.method, 'method') as ForecastMethod;
    if (!methods.includes(method)) throw new Error('预测数据 method 无效');
    return method;
  });
  // 截止日由后端始终返回；展示层再决定是否隐藏说明，契约层不能把它清空。
  const cutoff = raw.dataCutoff == null || raw.dataCutoff === '' ? '' : text(raw.dataCutoff, 'dataCutoff');
  const chart = normalizeForecastChartResponse({ status: raw.status, dataCutoff: cutoff || '1970-01-01', objects: entries });
  return { ...chart, dataCutoff: cutoff,
    objects: chart.objects.map((item, index) => ({ ...item, method: usedMethods[index] })) };
}
function normalizeMethod(value: unknown): ForecastMethodResult {
  const item = object(value, 'method');
  const method = text(item.method, 'method') as ForecastMethod;
  if (!methods.includes(method)) throw new Error('预测数据 method 无效');
  const backtest = normalizeBacktest(item.backtest);
  return { method, status: text(item.status, 'method.status'), forecast: points(item.forecast), backtest, limitations: limitations(item.limitations),
    calculatedAt: item.calculatedAt == null ? null : text(item.calculatedAt, 'calculatedAt') };
}

/** API 边界严格区分缺失和真实零值，部分失败对象保留原因。 */
export function normalizeForecastResponse(value: unknown): ForecastResponse {
  const raw = object(value, 'response');
  return { status: text(raw.status, 'status'), dataCutoff: text(raw.dataCutoff, 'dataCutoff'),
    calculatedAt: raw.calculatedAt == null ? null : text(raw.calculatedAt, 'calculatedAt'),
    objects: list(raw.objects, 'objects').map(entry => {
      const item = object(entry, 'object');
      if (!isId(item.productId)) throw new Error('预测数据 productId 无效');
      if (item.warehouseScope !== 'ALL' && item.warehouseScope !== 'SPECIFIC') throw new Error('预测数据 warehouseScope 无效');
      const warehouseId = item.warehouseId == null ? null : text(item.warehouseId, 'warehouseId');
      if (item.warehouseScope === 'SPECIFIC' && !isId(warehouseId)) throw new Error('预测数据 warehouseId 无效');
      return { productId: item.productId, productName: typeof item.productName === 'string' ? item.productName : '',
        warehouseScope: item.warehouseScope, warehouseId, warehouseName: item.warehouseName == null ? null : text(item.warehouseName, 'warehouseName'),
        warehouseStatus: item.warehouseStatus == null ? null : number(item.warehouseStatus, 'warehouseStatus'),
        unitName: typeof item.unitName === 'string' ? item.unitName : '', status: text(item.status, 'object.status'), history: points(item.history),
        methods: list(item.methods, 'methods').map(normalizeMethod), limitations: limitations(item.limitations) };
    }) };
}
