import { http } from '@/api/http';
import { normalizeForecastChartResponse, type ForecastChartObject, type ForecastChartResponse, type ForecastObjectRequest, type ForecastRequest } from './forecast-contract';

type TaskReference = ForecastObjectRequest & { taskId: string };
type TaskStatus = { status: string; result: unknown; message: string | null };
const options = { timeout: 15000, skipPageLoading: true, suppressErrorToast: true };
const POLL_INTERVAL_MS = 2000;
// 后端任务最多等待 420 秒，前端额外保留提交和结果读取时间。
const POLL_LIMIT_MS = 450000;

function failedObject(item: ForecastObjectRequest, reason: string): ForecastChartObject {
  return { ...item, warehouseId: item.warehouseId ?? null, productName: '', warehouseName: null, warehouseStatus: null,
    unitName: '', status: 'FAILED', history: [], forecast: [], backtest: null, reason };
}

/** 每个对象独立等待任务，某个对象失败不会丢弃其他对象的结果。 */
export async function getDashboardForecast(request: ForecastRequest, isCurrent: () => boolean = () => true): Promise<ForecastChartResponse> {
  const deadline = Date.now() + POLL_LIMIT_MS;
  const response = await http.post<{ data: { tasks: TaskReference[] } }>('/dashboard/forecast/tasks', request, options);
  const tasks = response.data.data.tasks;
  if (!Array.isArray(tasks) || tasks.length !== request.objects.length) throw new Error('预测任务返回异常，请重试');
  const results = await Promise.all(request.objects.map(async item => {
    const task = tasks.find(entry => entry.productId === item.productId && entry.warehouseScope === item.warehouseScope && (entry.warehouseId ?? null) === (item.warehouseId ?? null));
    if (!task?.taskId) return { object: failedObject(item, '预测任务创建失败'), cutoff: '' };
    try {
      while (isCurrent() && Date.now() < deadline) {
        const statusResponse = await http.get<{ data: TaskStatus }>(`/dashboard/forecast/tasks/${encodeURIComponent(task.taskId)}`, { ...options, timeout: Math.min(options.timeout, deadline - Date.now()) });
        const status = statusResponse.data.data;
        if (Date.now() >= deadline) break;
        if (status.status === 'COMPLETED') {
          const result = normalizeForecastChartResponse(status.result);
          const object = result.objects.find(entry => entry.productId === item.productId && entry.warehouseScope === item.warehouseScope && entry.warehouseId === (item.warehouseId ?? null));
          if (!object) throw new Error('预测结果与所选对象不一致');
          return { object, cutoff: result.dataCutoff };
        }
        if (status.status === 'FAILED' || status.status === 'TIMEOUT' || status.status === 'INSUFFICIENT_DATA') return { object: failedObject(item, status.message || '预测任务失败，请重试'), cutoff: '' };
        if (status.status !== 'PENDING' && status.status !== 'RUNNING') throw new Error('预测任务状态异常');
        await new Promise(resolve => setTimeout(resolve, Math.min(POLL_INTERVAL_MS, Math.max(0, deadline - Date.now()))));
      }
      return { object: failedObject(item, '预测等待超时，请重试'), cutoff: '' };
    } catch (error) {
      return { object: failedObject(item, Date.now() >= deadline ? '预测等待超时，请重试' : error instanceof Error ? error.message : '预测任务查询失败'), cutoff: '' };
    }
  }));
  const cutoff = results.find(item => item.cutoff)?.cutoff ?? '';
  if (results.some(item => item.cutoff && item.cutoff !== cutoff)) throw new Error('预测结果日期不一致，请重新计算');
  const failed = results.filter(item => item.object.status === 'FAILED').length;
  return { status: failed === results.length ? 'FAILED' : failed ? 'PARTIAL' : 'COMPLETED', dataCutoff: cutoff, objects: results.map(item => item.object) };
}
