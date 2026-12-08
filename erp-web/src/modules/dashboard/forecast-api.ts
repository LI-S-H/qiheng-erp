import { http } from '@/api/http';
import { normalizeForecastResultResponse, type ForecastChartResponse, type ForecastRequest } from './forecast-contract';

// 一次请求内等待服务端完成预测；前端等待略长于服务端 450s 上限，避免本地先断开。
const waitOptions = { timeout: 660000, skipPageLoading: true, suppressErrorToast: true };

/**
 * 提交全部预测对象并等待统一结果；服务端直接返回 forecastResults，没有批次可查询。
 *
 * <p>HTTP 断开只释放本次等待，服务端共享任务继续执行；用户重新发起时按计算指纹复用。
 * 条件变更后旧响应不能写入 store。</p>
 */
export async function getDashboardForecast(request: ForecastRequest, isCurrent: () => boolean = () => true, signal?: AbortSignal): Promise<ForecastChartResponse> {
  const response = await http.post<{ data: unknown }>('/dashboard/forecast/results', {
    forecastItems: request.objects.map(item => ({ ...item, method: request.method })),
    forecastPeriods: request.forecastPeriods,
    forceRefresh: request.forceRefresh,
  }, { ...waitOptions, signal });
  if (!isCurrent()) throw new Error('预测条件已变更');
  const result = normalizeForecastResultResponse(response.data.data);
  if (!['COMPLETED', 'PARTIAL', 'FAILED', 'TIMEOUT'].includes(result.status)) throw new Error('预测结果状态异常');
  if (result.objects.some(item => item.method !== request.method)) {
    throw new Error('预测结果方法与所选方法不一致');
  }
  if (result.objects.length !== request.objects.length) throw new Error('预测结果与所选对象不一致');
  for (let index = 0; index < request.objects.length; index++) {
    const selected = request.objects[index], item = result.objects[index];
    if (item.productId !== selected.productId || item.warehouseScope !== selected.warehouseScope || item.warehouseId !== (selected.warehouseId ?? null)) {
      throw new Error('预测结果与所选对象不一致');
    }
  }
  return result;
}