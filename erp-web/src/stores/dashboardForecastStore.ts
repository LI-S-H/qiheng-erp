import { defineStore } from 'pinia';
import { ref } from 'vue';
import { getApiErrorMessage } from '@/api/http';
import { getDashboardForecast } from '@/modules/dashboard/forecast-api';
import {
  buildForecastRequest,
  type ForecastChartResponse,
  type ForecastMethod,
  type ForecastObjectRequest,
} from '@/modules/dashboard/forecast-contract';

export type DashboardForecastSelection = ForecastObjectRequest & {
  productLabel: string;
  warehouseLabel: string;
};

/**
 * 工作台商品预测状态。
 *
 * <p>预测请求放在 store 里而不是面板组件里，切换页面时面板会卸载，但 store
 * 仍然保留已选对象、上次结果和进行中的等待；返回工作台后直接恢复展示。</p>
 */
export const useDashboardForecastStore = defineStore('dashboardForecast', () => {
  const selections = ref<DashboardForecastSelection[]>([]);
  const method = ref<ForecastMethod>('MOVING_AVERAGE');
  const days = ref(30);
  const result = ref<ForecastChartResponse | null>(null);
  const error = ref('');
  const busy = ref(false);
  const hasRun = ref(false);
  const fetchedAt = ref(0);
  let sequence = 0;
  let controller: AbortController | null = null;

  /** 条件变化后立刻作废旧请求和旧结果，避免返回页面时看到过期预测。 */
  function invalidateResult() {
    sequence++;
    controller?.abort();
    controller = null;
    busy.value = false;
    result.value = null;
    error.value = '';
  }

  /** 注销、切换账号或重置工作台时清空全部预测状态。 */
  function reset() {
    sequence++;
    controller?.abort();
    controller = null;
    selections.value = [];
    method.value = 'MOVING_AVERAGE';
    days.value = 30;
    result.value = null;
    error.value = '';
    busy.value = false;
    hasRun.value = false;
    fetchedAt.value = 0;
  }

  function addSelection(next: DashboardForecastSelection) {
    buildForecastRequest([...selections.value, next], method.value, Number(days.value));
    selections.value.push(next);
    error.value = '';
  }

  function removeSelection(index: number) {
    selections.value.splice(index, 1);
  }

  /**
   * 发起一次预测请求并等待服务端返回全部对象结果。
   *
   * <p>组件卸载后继续等待，完成时把结果写回 store；用户切换页面回来仍能看到上次结果。
   * 条件变化或注销会递增序号，旧请求返回后自行丢弃，不覆盖新状态。</p>
   */
  async function calculate(forceRefresh = false): Promise<void> {
    try {
      const request = buildForecastRequest(selections.value, method.value, Number(days.value), forceRefresh);
      const current = ++sequence;
      controller?.abort();
      const activeController = new AbortController();
      controller = activeController;
      busy.value = true;
      error.value = '';
      try {
        const response = await getDashboardForecast(request, () => current === sequence, activeController.signal);
        if (current !== sequence) return;
        result.value = {
          ...response,
          objects: response.objects.map(item => {
            const selected = selections.value.find(entry => entry.productId === item.productId
              && entry.warehouseScope === item.warehouseScope
              && (entry.warehouseId ?? null) === item.warehouseId);
            return {
              ...item,
              productName: item.productName || selected?.productLabel || '',
              warehouseName: item.warehouseName || selected?.warehouseLabel || null,
            };
          }),
        };
        hasRun.value = response.objects.some(item => item.status === 'COMPLETED' || item.status === 'PARTIAL');
        fetchedAt.value = Date.now();
      } catch (e) {
        if (current === sequence) {
          result.value = null;
          error.value = getApiErrorMessage(e) || '预测暂时不可用，请稍后重试';
        }
      } finally {
        if (controller === activeController) controller = null;
        if (current === sequence) busy.value = false;
      }
    } catch (e) {
      error.value = e instanceof Error ? e.message : '请检查预测条件';
    }
  }

  return {
    selections,
    method,
    days,
    result,
    error,
    busy,
    hasRun,
    fetchedAt,
    invalidateResult,
    reset,
    addSelection,
    removeSelection,
    calculate,
  };
});
