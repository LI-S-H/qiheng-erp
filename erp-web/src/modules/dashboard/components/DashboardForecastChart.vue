<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue';
import type { ForecastChartObject, ForecastPoint } from '../forecast-contract';
import { dateAxisIndexes } from '../dashboard-axis';

const props = defineProps<{ objects: ForecastChartObject[]; cutoff: string; colors: string[] }>();
const host = ref<HTMLElement | null>(null);
const width = ref(640);
const cursor = ref<number | null>(null);
let observer: ResizeObserver | undefined;
const dates = computed(() => [...new Set(props.objects.flatMap(item => [...item.history, ...item.forecast].map(point => point.date)))].sort());
const max = computed(() => {
  const value = Math.max(1, ...props.objects.flatMap(item =>
    [...item.history, ...item.forecast].flatMap(point => [point.quantity, point.upper ?? point.quantity])));
  const base = 10 ** Math.floor(Math.log10(value / 4));
  const step = Math.ceil(value / 4 / base) * base;
  return step * 4;
});
const left = 50, top = 24, bottom = 224, height = 258;
const right = computed(() => Math.max(left + 20, width.value - 24));
const x = (index: number) => left + (right.value - left) * index / Math.max(1, dates.value.length - 1);
const y = (value: number) => bottom - value / max.value * (bottom - top);
const linePath = (values: { date: string; quantity: number }[]): string => {
  const count = values.length;
  if (!count) return '';
  const xs = values.map(point => x(dates.value.indexOf(point.date)));
  const ys = values.map(point => y(point.quantity));
  if (count === 1) return `M${xs[0]},${ys[0]}`;
  const dx: number[] = [], slopes: number[] = [];
  for (let index = 0; index < count - 1; index++) {
    dx[index] = xs[index + 1] - xs[index];
    slopes[index] = (ys[index + 1] - ys[index]) / dx[index];
  }
  const tangents = new Array<number>(count);
  tangents[0] = slopes[0];
  tangents[count - 1] = slopes[count - 2];
  for (let index = 1; index < count - 1; index++) {
    tangents[index] = slopes[index - 1] * slopes[index] <= 0 ? 0 : (slopes[index - 1] + slopes[index]) / 2;
  }
  for (let index = 0; index < count - 1; index++) {
    if (slopes[index] === 0) {
      tangents[index] = 0;
      tangents[index + 1] = 0;
      continue;
    }
    const a = tangents[index] / slopes[index];
    const b = tangents[index + 1] / slopes[index];
    const norm = a * a + b * b;
    if (norm > 9) {
      const scale = 3 / Math.sqrt(norm);
      tangents[index] = scale * a * slopes[index];
      tangents[index + 1] = scale * b * slopes[index];
    }
  }
  let path = `M${xs[0]},${ys[0]}`;
  for (let index = 0; index < count - 1; index++) {
    const handle = dx[index] / 3;
    path += ` C${xs[index] + handle},${ys[index] + tangents[index] * handle}`
      + ` ${xs[index + 1] - handle},${ys[index + 1] - tangents[index + 1] * handle}`
      + ` ${xs[index + 1]},${ys[index + 1]}`;
  }
  return path;
};
/** 预测区间带：所有预测点都有上下界时才绘制，缺失时退化为只画点预测。 */
const bandPath = (values: ForecastPoint[]): string => {
  if (!values.length || values.some(point => point.lower === null || point.upper === null)) {
    return '';
  }
  const xs = values.map(point => x(dates.value.indexOf(point.date)));
  const lowers = values.map(point => y(point.lower!));
  const uppers = values.map(point => y(point.upper!));
  let path = `M${xs[0]},${lowers[0]}`;
  for (let index = 1; index < values.length; index++) {
    path += ` L${xs[index]},${lowers[index]}`;
  }
  for (let index = values.length - 1; index >= 0; index--) {
    path += ` L${xs[index]},${uppers[index]}`;
  }
  return `${path} Z`;
};
const hasInterval = (item: ForecastChartObject): boolean =>
  item.forecast.length > 1
  && item.forecast.every(point => point.lower !== null && point.upper !== null)
  && item.forecast.some(point => point.lower !== null && point.upper !== null && point.upper > point.lower);
const hasAnyInterval = computed(() => props.objects.some(hasInterval));
const tooltipName = (item: ForecastChartObject): string =>
  `${item.productName || item.productId} · ${item.warehouseName || (item.warehouseScope === 'ALL' ? '全部仓库' : item.warehouseId)}`;
const range = (item: ForecastChartObject, date: string): string | null => {
  const point = item.forecast.find(entry => entry.date === date);
  if (!point || point.lower === null || point.upper === null) {
    return null;
  }
  return `${point.lower.toFixed(2)}–${point.upper.toFixed(2)}`;
};
const labels = computed(() => dateAxisIndexes(dates.value.length, right.value - left, 62));
const selected = computed(() => cursor.value === null ? null : dates.value[cursor.value]);
const tooltipWidth = computed(() => Math.min(360, Math.max(160, width.value - 8)));
function move(event: MouseEvent) {
  if (!host.value || !dates.value.length) return;
  const offset = event.clientX - host.value.getBoundingClientRect().left;
  cursor.value = Math.round(Math.max(0, Math.min(1, (offset - left) / (right.value - left))) * (dates.value.length - 1));
}
function key(event: KeyboardEvent) {
  if (!['ArrowLeft', 'ArrowRight', 'Home', 'End'].includes(event.key) || !dates.value.length) return;
  event.preventDefault();
  cursor.value = event.key === 'Home' ? 0 : event.key === 'End' ? dates.value.length - 1
    : Math.max(0, Math.min(dates.value.length - 1, (cursor.value ?? 0) + (event.key === 'ArrowRight' ? 1 : -1)));
}
function value(item: ForecastChartObject, date: string) {
  return [...item.history, ...item.forecast].find(point => point.date === date)?.quantity;
}
onMounted(() => { observer = new ResizeObserver(entries => { width.value = Math.max(180, entries[0].contentRect.width); }); if (host.value) observer.observe(host.value); });
onBeforeUnmount(() => observer?.disconnect());
</script>

<template>
  <div ref="host" class="dashboard-trend-chart-wrap forecast-trend-chart" tabindex="0" role="group" aria-label="销量预测趋势图，使用左右方向键查看每日数据" @mousemove="move" @mouseleave="cursor = null" @blur="cursor = null" @keydown="key">
    <svg class="dashboard-trend-chart" :viewBox="`0 0 ${width} ${height}`" :width="width" :height="height" role="img" :aria-label="hasAnyInterval ? '历史销量与预测数量，预测带 95% 近似参考区间' : '历史销量与预测数量'">
      <g class="dashboard-grid-lines"><text :x="left - 10" y="8" text-anchor="end" class="forecast-axis-title">数量</text><template v-for="n in 5" :key="n"><line :x1="left" :x2="right" :y1="y((n - 1) * max / 4)" :y2="y((n - 1) * max / 4)" /><text :x="left - 10" :y="y((n - 1) * max / 4) + 4" text-anchor="end">{{ Number(((n - 1) * max / 4).toFixed(2)) }}</text></template></g>
      <line v-if="dates.some(date => date > cutoff)" :x1="x(dates.findIndex(date => date > cutoff))" :x2="x(dates.findIndex(date => date > cutoff))" :y1="top" :y2="bottom" stroke="#9aa9b8" stroke-dasharray="3 4" />
      <template v-for="(item, index) in objects" :key="`${item.productId}-${item.warehouseId}`">
        <path v-if="item.history.length" class="dashboard-trend-line" :stroke="colors[index]" :d="linePath(item.history)" />
        <path v-if="hasInterval(item)" class="forecast-interval-band" :fill="colors[index]" :d="bandPath(item.forecast)" pointer-events="none" />
        <path v-if="item.forecast.length" class="dashboard-trend-line" :stroke="colors[index]" stroke-dasharray="6 4" :d="linePath(item.history.length ? [item.history[item.history.length - 1], ...item.forecast] : item.forecast)" />
      </template>
      <g class="dashboard-trend-labels"><text v-for="index in labels" :key="index" :x="x(index)" :y="height - 9" text-anchor="middle">{{ dates[index].slice(-5) }}</text></g>
      <g v-if="cursor !== null && selected" class="dashboard-chart-cursor"><line :x1="x(cursor)" :x2="x(cursor)" :y1="top" :y2="bottom" /><template v-for="(item, index) in objects" :key="index"><circle v-if="value(item, selected) !== undefined" :cx="x(cursor)" :cy="y(value(item, selected)!)" r="4.5" :fill="colors[index]" /></template></g>
    </svg>
    <div v-if="selected" class="dashboard-trend-tooltip forecast-tooltip" role="tooltip" :style="{ left: `${Math.max(4, Math.min(x(cursor!) + 12, width - tooltipWidth - 4))}px`, top: '30px', width: `${tooltipWidth}px` }">
      <strong>{{ selected }} · {{ selected <= cutoff ? '历史' : '预测' }}</strong>
      <div v-for="(item, index) in objects" :key="index" class="forecast-tooltip-row">
        <span class="forecast-tooltip-name" :title="tooltipName(item)">
          <i :style="{ background: colors[index] }" />
          <span class="forecast-tooltip-name-text">{{ tooltipName(item) }}</span>
        </span>
        <span class="forecast-tooltip-value">
          <b v-if="value(item, selected) !== undefined">{{ value(item, selected)!.toFixed(2) }} {{ item.unitName }}</b>
          <b v-else>—</b>
          <small v-if="value(item, selected) !== undefined && range(item, selected)">
            参考范围 {{ range(item, selected) }}<template v-if="item.unitName">{{ ' ' + item.unitName }}</template>
          </small>
        </span>
      </div>
    </div>
  </div>
</template>

<style scoped>
.forecast-trend-chart { margin: 12px 0 0; cursor: crosshair; }
.forecast-interval-band { opacity: 0.12; }
.forecast-tooltip-row { display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: start; gap: 12px; padding: 5px 0; color: #78859a; }
.forecast-tooltip-name { min-width: 0; display: flex; align-items: center; gap: 6px; overflow: hidden; }
.forecast-tooltip-name i { display: block; width: 6px; height: 6px; border-radius: 50%; flex: none; }
.forecast-tooltip-name-text { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.forecast-tooltip-value { display: grid; justify-items: end; gap: 2px; text-align: right; white-space: nowrap; }
.forecast-tooltip-value b { color: #26354a; font-weight: 500; font-variant-numeric: tabular-nums; }
.forecast-tooltip-value small { color: #78859a; font-size: 11px; font-weight: 400; }
</style>
