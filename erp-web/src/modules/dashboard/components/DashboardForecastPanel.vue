<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { storeToRefs } from 'pinia';
import AnchoredSelect from '@/components/common/AnchoredSelect.vue';
import RemoteSearchSelect, { type RemoteSearchOption } from '@/components/common/RemoteSearchSelect.vue';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { getApiErrorMessage } from '@/api/http';
import { listProducts } from '@/modules/product/products/api';
import { listWarehouses } from '@/modules/warehouse/warehouses/api';
import { useAuthStore } from '@/modules/auth/stores/authStore';
import { useDashboardForecastStore, type DashboardForecastSelection } from '@/stores/dashboardForecastStore';
import DashboardForecastChart from './DashboardForecastChart.vue';
import { describeForecastBacktest, forecastUnitsComparable, type ForecastMethod, type ForecastChartObject } from '../forecast-contract';

const authStore = useAuthStore();
const forecastStore = useDashboardForecastStore();
const { selections, method, days, result, error, busy, hasRun } = storeToRefs(forecastStore);
const canForecast = computed(() => ['dashboard:overview:query', 'product:query', 'warehouse:query'].every(code => authStore.hasPermission(code)));
const product = ref('');
const productLabel = ref('');
const warehouse = ref('all');
const warehouseLabel = ref('全部仓库');
const colors = ['#3575ca', '#15977f', '#d89432'];

const algorithmLimitations = computed(() => {
  const parts = (result.value?.objects ?? [])
    .filter(item => item.status === 'COMPLETED')
    .flatMap(item => item.reason ? item.reason.split('；') : []);
  return [...new Set(parts.map(part => part.trim()).filter(Boolean))].join('；');
});
const methodOptions = [
  { value: 'MOVING_AVERAGE', label: '移动平均' },
  { value: 'HOLT', label: 'Holt 趋势' }, { value: 'SEASONAL_NAIVE', label: '季节性最近值' },
  { value: 'CROSTON', label: 'Croston 间歇需求' },
  { value: 'HOLT_WINTERS', label: 'Holt-Winters 周季节' }, { value: 'TSB', label: 'TSB 间歇需求' },
  { value: 'LIGHTGBM', label: 'LightGBM' },
];

function searchField(keyword: string, code: string, name: string) {
  return keyword ? { [/^[a-zA-Z0-9_-]+$/.test(keyword) ? code : name]: keyword } : {};
}
async function productOptions(keyword: string): Promise<RemoteSearchOption[]> {
  try {
    const page = await listProducts({ pageNum: 1, pageSize: 10, ...searchField(keyword, 'productCode', 'productName') }, { skipPageLoading: true, suppressErrorToast: true });
    return page.records.map(item => ({ value: item.productId, label: `${item.productCode} ${item.productName}${item.status === 0 ? '（已停用）' : ''}` }));
  } catch (e) { error.value = getApiErrorMessage(e) || '商品查询失败，请检查权限后重试'; return []; }
}
async function warehouseOptions(keyword: string): Promise<RemoteSearchOption[]> {
  try {
    const page = await listWarehouses({ pageNum: 1, pageSize: 10, ...searchField(keyword, 'warehouseCode', 'warehouseName') }, { skipPageLoading: true, suppressErrorToast: true });
    return page.records.map(item => ({ value: item.warehouseId, label: `${item.warehouseCode} ${item.warehouseName}${item.status === 0 ? '（已停用）' : ''}` }));
  } catch (e) { error.value = getApiErrorMessage(e) || '仓库查询失败，请检查权限后重试'; return []; }
}
function addSelection() {
  const next: DashboardForecastSelection = warehouse.value === 'all'
    ? { productId: product.value, productLabel: productLabel.value, warehouseScope: 'ALL', warehouseLabel: '全部仓库' }
    : { productId: product.value, productLabel: productLabel.value, warehouseScope: 'SPECIFIC', warehouseId: warehouse.value, warehouseLabel: warehouseLabel.value };
  try {
    forecastStore.addSelection(next);
  } catch (e) { error.value = e instanceof Error ? e.message : '请选择预测对象'; }
}
function removeSelection(index: number) { forecastStore.removeSelection(index); }
// 条件改变后不能展示旧结果；store 内部序号阻止迟到的响应覆盖当前选择。
watch([selections, days], () => { forecastStore.invalidateResult(); hasRun.value = false; }, { deep: true });
watch(method, () => { const shouldRun = hasRun.value; forecastStore.invalidateResult(); hasRun.value = false; if (shouldRun && selections.value.length) void calculate(false); });
function calculate(forceRefresh = false) { void forecastStore.calculate(forceRefresh); }
const chartDates = computed(() => [...new Set(result.value?.objects.flatMap(item => [...item.history, ...item.forecast].map(point => point.date)) ?? [])].sort());
const mixedUnits = computed(() => {
  const units = result.value?.objects.filter(item => item.history.length || item.forecast.length).map(item => item.unitName) ?? [];
  return units.length > 0 && !forecastUnitsComparable(units);
});
const hasInterval = computed(() => (result.value?.objects ?? [])
  .some(item => item.forecast.length > 1
    && item.forecast.every(point => point.lower !== null && point.upper !== null)
    && item.forecast.some(point => point.lower !== null && point.upper !== null && point.upper > point.lower)));
const backtestItems = computed(() => (result.value?.objects ?? []).filter(item => item.backtest));
function itemLabel(item: ForecastChartObject): string {
  return `${item.productName || item.productId} · ${item.warehouseName || (item.warehouseScope === 'ALL' ? '全部仓库' : item.warehouseId)}`;
}
function quantity(item: ForecastChartObject, date: string) {
  const value = [...item.history, ...item.forecast].find(point => point.date === date)?.quantity;
  if (value === undefined) return '—';
  const text = date > (result.value?.dataCutoff ?? '') ? value.toFixed(2) : String(value);
  return item.unitName ? `${text} ${item.unitName}` : text;
}
</script>

<template>
  <section class="forecast-panel" data-dashboard-forecast>
    <header class="forecast-heading"><div><h2>商品需求预测</h2><p>按确认销售出库数量预测，最多对比 3 个商品和仓库范围</p></div></header>
    <p v-if="!canForecast" class="forecast-empty" role="status">暂无预测权限，请联系管理员开通工作台、商品和仓库查询权限。</p>
    <template v-else>
    <div class="forecast-comparison"><strong>预测对象 <small>（最多 3 组）</small></strong><div class="forecast-controls">
      <label><span>商品</span><RemoteSearchSelect :model-value="product" :selected-label="productLabel" :fetch-options="productOptions" placeholder="选择商品" search-placeholder="输入商品编码或名称" @select="option => { product = String(option.value); productLabel = option.label; }" /></label>
      <label><span>仓库范围</span><RemoteSearchSelect :model-value="warehouse" :selected-label="warehouseLabel" :fetch-options="warehouseOptions" placeholder="全部仓库" search-placeholder="输入仓库编码或名称" clearable clear-value="all" clear-label="全部仓库" @select="option => { warehouse = String(option.value); warehouseLabel = option.label; }" /></label>
      <Button variant="default" :disabled="selections.length >= 3" @click="addSelection">添加商品</Button>
    </div>
    <div v-if="selections.length" class="forecast-selected" aria-label="已选预测对象"><span v-for="(item, index) in selections" :key="`${item.productId}-${item.warehouseId ?? 'all'}`" class="forecast-chip"><i :style="{ background: colors[index] }" />{{ item.productLabel }} · {{ item.warehouseLabel }}<button :aria-label="`移除${item.productLabel} ${item.warehouseLabel}`" @click="removeSelection(index)">×</button></span></div>
    </div>
    <div class="forecast-controls forecast-controls--method">
      <label><span>预测方法</span><AnchoredSelect :model-value="method" :options="methodOptions" @update:model-value="value => method = String(value) as ForecastMethod" /></label>
      <div class="forecast-days"><span>预测天数</span><div><button v-for="n in [7, 14, 30]" :key="n" :aria-pressed="days === n" @click="days = n">{{ n }}天</button></div></div>
      <label class="forecast-custom-days"><span>自定义（1–90天）</span><Input v-model.number="days" type="number" min="1" max="90" aria-label="自定义预测天数" placeholder="1–90天" /></label>
      <Button :disabled="busy" @click="calculate(hasRun)">{{ busy ? '预测中…' : hasRun ? '重新计算' : '开始预测' }}</Button>
    </div>
    <p v-if="error" class="forecast-error" role="alert">{{ error }}</p>
    <p v-if="!result && !busy" class="forecast-empty">选择商品与仓库范围后，开始预测</p>
    <p v-if="busy" class="forecast-empty" aria-live="polite">正在计算预测，请稍候…</p>
    <template v-if="result && !busy">
      
      <p v-if="mixedUnits && chartDates.length" class="forecast-unit-note" role="status">对比对象单位不一致，图表按数量趋势展示，表格按各商品单位展示。</p>
      <template v-if="chartDates.length">
        <DashboardForecastChart :objects="result.objects" :cutoff="result.dataCutoff" :colors="colors" />
        <p v-if="hasInterval" class="forecast-interval-note">阴影表示未来实际销量可能落入的 95% 近似参考范围，越宽表示不确定性越大；把鼠标移到图表上可查看每日预测值和区间。</p>
        <div class="forecast-legend"><span v-for="(item, index) in result.objects" :key="index"><i :style="{ background: colors[index] }" />{{ item.productName || item.productId }} · {{ item.warehouseName || (item.warehouseScope === 'ALL' ? '全部仓库' : item.warehouseId) }} · {{ item.unitName }}{{ item.warehouseStatus === 0 ? '（已停用）' : '' }}</span><span>实线：历史　虚线：预测<template v-if="hasInterval">　阴影：95% 近似参考区间</template></span><span v-if="result.dataCutoff">数据截至 {{ result.dataCutoff }}</span></div>
        <div class="dashboard-trend-values-scroll forecast-table" tabindex="0" role="region" aria-label="每日销量与预测数量，左右滚动查看更多日期"><table class="dashboard-trend-values"><thead><tr><th class="dashboard-trend-values__label">日期 / 数量</th><th v-for="date in chartDates" :key="date" :class="{ 'forecast-future': date > result.dataCutoff }">{{ date.slice(-5) }}{{ date > result.dataCutoff ? ' 预测' : '' }}</th></tr></thead><tbody><tr v-for="(item, index) in result.objects" :key="index"><th class="dashboard-trend-values__label" scope="row">{{ item.productName || item.productId }} · {{ item.warehouseName || (item.warehouseScope === 'ALL' ? '全部仓库' : item.warehouseId) }}</th><td v-for="date in chartDates" :key="date">{{ quantity(item, date) ?? '—' }}</td></tr></tbody></table></div>
      </template>
      <div v-if="backtestItems.length || algorithmLimitations || result.objects.some(item => item.reason && item.status !== 'COMPLETED')" class="forecast-validation" aria-label="历史验证与算法限制">
        <div v-if="backtestItems.length === 1" class="forecast-validation-line">
          <strong>历史回测：</strong>{{ itemLabel(backtestItems[0]) }}：{{ describeForecastBacktest(backtestItems[0].backtest, backtestItems[0].unitName) }}
        </div>
        <div v-else-if="backtestItems.length > 1" class="forecast-validation-line">
          <strong>历史回测：</strong>
          <ul class="forecast-backtest-list">
            <li v-for="(item, index) in backtestItems" :key="`backtest-${index}`">
              {{ itemLabel(item) }}：{{ describeForecastBacktest(item.backtest, item.unitName) }}
            </li>
          </ul>
        </div>
        <p v-if="hasInterval" class="forecast-validation-line">
          <strong>参考区间：</strong>基于回测残差估算，样本较少时仅供参考，不是保证。
        </p>
        <p v-if="algorithmLimitations" class="forecast-validation-line">
          <strong>算法限制：</strong>{{ algorithmLimitations }}
        </p>
        <p v-for="(item, index) in result.objects.filter(entry => entry.reason && entry.status !== 'COMPLETED')" :key="`error-${index}`" class="forecast-error" role="status">
          {{ item.productName || item.productId }} · {{ item.warehouseName || item.warehouseId || '全部仓库' }}：{{ item.reason }}
        </p>
      </div>
      <p v-if="!chartDates.length && !result.objects.some(item => item.reason)" class="forecast-empty">暂无可展示的预测数据</p>
    </template>
    </template>
  </section>
</template>

<style scoped>
.forecast-panel { min-width: 0; margin-bottom: 18px; padding: 22px; border: 1px solid #e6ebf1; border-radius: 12px; background: #fff; color: #25364c; }
.forecast-validation { margin-top: 10px; color: #52647a; font-size: 12px; line-height: 1.6; }
.forecast-validation-line { margin-top: 10px; color: #52647a; font-size: 12px; line-height: 1.6; }
.forecast-backtest-list { margin: 4px 0 0; padding-left: 18px; list-style: disc; }
.forecast-backtest-list li { margin-top: 3px; }
.forecast-validation-line strong { color: #25364c; font-weight: 600; }
.forecast-comparison { margin-top: 16px; padding: 14px; border: 1px solid #e6ebf1; border-radius: 8px; background: #f8fafc; }
.forecast-comparison strong { font-size: 13px; font-weight: 600; }.forecast-comparison small { color: #758398; font-weight: 400; }.forecast-comparison .forecast-controls { margin-top: 10px; }
.forecast-comparison .forecast-controls label { min-width: 0; grid-template-columns: minmax(0, 1fr); }
.forecast-days { min-width: 0; max-width: 100%; }.forecast-days > div { flex-wrap: wrap; }.forecast-days button, .forecast-days small { white-space: nowrap; }
.forecast-controls--method label.forecast-custom-days { width: 118px; }
.forecast-interval-note { margin: 8px 0 0; color: #758398; font-size: 12px; line-height: 1.7; }
.forecast-legend { display: flex; flex-wrap: wrap; gap: 14px; padding: 12px 0; color: #758398; font-size: 12px; }.forecast-legend i { display: inline-block; width: 7px; height: 7px; margin-right: 6px; border-radius: 50%; }.forecast-table { margin: 0; }.forecast-table .forecast-future { background: #edf4ff; }.forecast-unit-note { margin: 0 0 10px; color: #8a6d3b; font-size: 12px; line-height: 1.6; }
.forecast-tick { fill: #758398; font-size: 11px; }
.forecast-inspection { display: flex; flex-wrap: wrap; gap: 6px 16px; min-height: 26px; padding: 8px 3.75%; color: #52647a; font-size: 12px; }
.forecast-inspection strong { color: #25364c; }.forecast-inspection i { display: inline-block; width: 8px; height: 8px; margin-right: 5px; border-radius: 50%; }
.forecast-heading h2 { margin: 0; font-size: 16px; font-weight: 600; }.forecast-heading p { margin: 5px 0 0; color: #758398; font-size: 12px; }
.forecast-controls { display: flex; flex-wrap: wrap; align-items: end; gap: 12px; margin-top: 18px; }.forecast-controls label { display: grid; gap: 6px; width: 220px; font-size: 12px; color: #66768b; }.forecast-controls--method label { width: 170px; }.forecast-days { color: #66768b; font-size: 12px; }.forecast-days>div { display: flex; gap: 5px; align-items: center; margin-top: 6px; }.forecast-days button { height: 36px; padding: 0 10px; border: 1px solid #e4eaf1; border-radius: 6px; }.forecast-days button[aria-pressed=true] { background: #eaf2fd; color: #2468b9; }.forecast-days input { width: 78px; height: 36px; }.forecast-selected { display: flex; gap: 8px; flex-wrap: wrap; margin-top: 14px; }.forecast-chip { display: flex; align-items: center; gap: 6px; padding: 5px 9px; border-radius: 6px; background: #f4f7fa; font-size: 12px; }.forecast-chip i,.forecast-result i { display: inline-block; width: 8px; height: 8px; border-radius: 50%; }.forecast-chip button { padding-left: 4px; font-size: 16px; }.forecast-empty { padding: 35px 0; text-align: center; color: #8794a3; font-size: 13px; }.forecast-error { margin-top: 12px; color: #ad5252; font-size: 13px; }.forecast-chart { margin-top: 16px; }.forecast-chart svg { width: 100%; height: 190px; overflow: visible; }.forecast-axis { display: flex; justify-content: space-between; padding: 0 3.75%; font-size: 11px; color: #8794a3; }.forecast-result { margin-top: 12px; padding-top: 12px; border-top: 1px solid #edf1f5; font-size: 13px; }.forecast-result strong { font-weight: 500; }.forecast-result strong i { margin-right: 7px; }.forecast-result small, .forecast-result p { color: #758398; }.forecast-result p { margin: 5px 0; font-size: 12px; }
@media (max-width: 640px) { .forecast-controls label { width: 100%; }.forecast-panel { padding: 16px; } }
</style>
