<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import { toast } from 'vue-sonner';
import { getApiErrorMessage } from '@/api/http';
import ConfirmDialog from '@/components/common/ConfirmDialog.vue';
import OrderDatePicker from '@/components/common/OrderDatePicker.vue';
import RemoteSearchSelect from '@/components/common/RemoteSearchSelect.vue';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogScrollArea, DialogTitle } from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { ScrollArea } from '@/components/ui/scroll-area';
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/ui/table';
import { Textarea } from '@/components/ui/textarea';
import { isPastDate } from '@/shared/utils/date';
import { MAX_SAFE_MONEY } from '@/shared/utils/money';
import { getPurchaseOrderDetail, getSupplierDetail, listEnabledWarehouseOptions } from '@/modules/purchase/api';
import { getWarehouseDetail } from '@/modules/warehouse/warehouses/api';
import RejectDraftDialog from './RejectDraftDialog.vue';
import {
  confirmPurchaseDraftCreate,
  findDraftLine,
  getPurchaseDraftExecution,
  loadPurchaseDraftContext,
  resolvePurchaseDraft,
  searchDraftSupplierProducts,
  updatePurchaseOrderFromDraft,
} from './purchase-draft-api';
import {
  PURCHASE_DRAFT_REJECT_REASONS,
  type PurchaseDraftConfirmRequest,
  type PurchaseDraftConfirmResponse,
  type PurchaseDraftHeader,
  type PurchaseDraftLine,
  type PurchaseDraftRequest,
} from './purchase-draft-types';

const props = defineProps<{
  open: boolean;
  request: PurchaseDraftRequest | null;
  conversationId: string;
  /** 创建新草稿或修改已有采购单。 */
  action?: 'CREATE' | 'UPDATE';
}>();

const emit = defineEmits<{
  'update:open': [value: boolean];
  settled: [context: { conversationId: string; callId: string }];
}>();

/** 确认动作：创建、保存编辑、放弃编辑。 */
type ConfirmAction = 'create' | 'update' | 'discard' | 'close';

const isUpdate = computed(() => props.action === 'UPDATE');
const orderVersion = ref<number | null>(null);
const existingOrderNo = ref('');
const existingOrderStatus = ref('');

const loading = ref(false);
const loadError = ref('');
const mode = ref<'readonly' | 'edit'>('readonly');
const submitting = ref(false);
const supplierLabel = ref('');
const warehouseLabel = ref('');
const originalWarehouseLabel = ref('');
const lines = ref<PurchaseDraftLine[]>([]);
const originalLines = ref<PurchaseDraftLine[]>([]);
const rejectOpen = ref(false);
const rejectReasons = ref<string[]>([]);
const rejectNote = ref('');
const rejectError = ref('');
const form = reactive({ warehouseId: '', expectedArrivalDate: '', remark: '', userNote: '' });
const originalForm = reactive({ warehouseId: '', expectedArrivalDate: '', remark: '' });
const errors = reactive<Record<string, string>>({});
const confirmState = reactive({ open: false, action: 'create' as ConfirmAction, title: '', description: '', confirmText: '', variant: 'default' as 'default' | 'warning' | 'destructive' });
/** 服务端记录的采购创建执行结果与 AI 确认状态；刷新后据此恢复界面。 */
const serverExecution = reactive({
  executed: false,
  confirmationStatus: '',
  purchaseOrderId: '',
  orderNo: '',
  orderStatus: '',
});
/** 结果未知或处理中时的提示与重试锁；重试必须保留用户原始决定。 */
const executionNotice = ref('');
const createRetryLocked = ref(false);
const pendingRetry = ref<PurchaseDraftConfirmRequest | null>(null);
const retryMode = ref<'APPROVE' | 'REJECT'>('APPROVE');

// 创建结果未确定时只能重发首次请求，界面不能接受不会随重试提交的修改。
const readonly = computed(() => mode.value === 'readonly'
  || (!isUpdate.value && (submitting.value || createRetryLocked.value)));
const canContinueCreate = computed(() =>
  !isUpdate.value && serverExecution.executed && serverExecution.confirmationStatus === 'PENDING');
const hasTerminalExecutionStatus = computed(() =>
  !isUpdate.value && !serverExecution.executed
  && ['REJECTED', 'CANCELLED', 'FAILED', 'EXPIRED', 'UNKNOWN'].includes(serverExecution.confirmationStatus));
const canRequeryExecution = computed(() =>
  !serverExecution.executed && ['EXPIRED', 'UNKNOWN'].includes(serverExecution.confirmationStatus));
const terminalLabel = computed(() => {
  switch (serverExecution.confirmationStatus) {
    case 'CANCELLED': return '已作废';
    case 'REJECTED': return '已驳回';
    case 'EXPIRED': return '已失效';
    case 'FAILED': return '创建失败';
    default: return '待核实';
  }
});
const dialogDescription = computed(() => {
  if (isUpdate.value) {
    return '确认采购单修改内容后保存；可编辑后补充说明，或驳回告知调整方向。';
  }
  if (serverExecution.executed) {
    return canContinueCreate.value ? '采购单已创建，请核对实际采购内容并继续交回 AI。' : '以下为采购单创建时的明细。';
  }
  if (hasTerminalExecutionStatus.value) {
    return '以下为原采购草稿，仅供查看。';
  }
  if (createRetryLocked.value) {
    return retryMode.value === 'REJECT' ? '重试将沿用原驳回原因和说明。' : '重试将使用下方已提交的采购内容。';
  }
  return '确认采购单内容后创建草稿；可编辑后补充说明，或驳回告知调整方向。';
});
const serverNotice = computed(() => {
  if (serverExecution.executed) {
    if (serverExecution.confirmationStatus === 'PENDING') {
      return '采购单已创建，AI 确认尚未完成，请继续交回 AI。';
    }
    if (serverExecution.confirmationStatus === 'RESOLVED') {
      return '采购单已创建并已完成 AI 确认。';
    }
    if (serverExecution.confirmationStatus === 'CANCELLED') {
      return '采购单已创建，但 AI 确认已作废，请勿重复创建。';
    }
    if (serverExecution.confirmationStatus === 'EXPIRED') {
      return '采购单已创建，但 AI 确认已失效，请勿重复创建。';
    }
    if (serverExecution.confirmationStatus === 'UNKNOWN') {
      return '采购单已创建，AI 确认状态暂时无法确认，请稍后重新查询。';
    }
    return '采购单已创建。';
  }
  switch (serverExecution.confirmationStatus) {
    case 'REJECTED':
      return '该采购草稿已驳回，无需重复操作。';
    case 'CANCELLED':
      return '该采购草稿已作废，不能继续创建采购单。';
    case 'FAILED':
      return '该采购确认已失败处理，请按 AI 提示调整后重新发起。';
    case 'EXPIRED':
      return '该确认已失效，请刷新会话后重新发起。';
    case 'UNKNOWN':
      return '确认状态暂时无法确认，请重新查询。';
    default:
      return executionNotice.value;
  }
});
const totalAmount = computed(() => lines.value.reduce((sum, line) => sum + lineAmount(line), 0));
const busy = computed(() => submitting.value || loading.value || Boolean(loadError.value));
const supplierId = ref('');
const rejectOptions = PURCHASE_DRAFT_REJECT_REASONS;
/** 选择「其他」时必须写清楚具体要求，否则模型无法据此调整。 */
const rejectOtherSelected = computed(() => rejectReasons.value.includes('其他'));

/** 每次打开都按最新草稿重新加载，避免沿用上一次确认页的状态。 */
watch(() => [props.open, props.request?.draftRequestId], ([open]) => {
  if (open) {
    void load();
  } else {
    resetState();
  }
}, { immediate: true });

/** 读取草稿展示信息并切回只读态。 */
async function load() {
  const request = props.request;
  if (!request) return;
  loading.value = true;
  loadError.value = '';
  mode.value = 'readonly';
  resetExecutionState();
  try {
    if (isUpdate.value) {
      await loadExistingOrder(request.draft);
    } else {
      await loadNewDraft(request.draft);
      await loadExecutionState();
    }
  } catch (error) {
    loadError.value = getApiErrorMessage(error) || '采购草稿加载失败，请重新发起采购需求';
  } finally {
    loading.value = false;
  }
}

/** 创建：按工具参数补齐名称和供货关系。 */
async function loadNewDraft(draft: PurchaseDraftHeader) {
  supplierId.value = draft.supplierId;
  const context = await loadPurchaseDraftContext(draft);
  supplierLabel.value = context.supplierLabel;
  warehouseLabel.value = context.warehouseLabel;
  originalWarehouseLabel.value = context.warehouseLabel;
  lines.value = context.lines.map(line => ({ ...line }));
  originalLines.value = context.lines.map(line => ({ ...line }));
  Object.assign(form, {
    warehouseId: draft.warehouseId,
    expectedArrivalDate: draft.expectedArrivalDate || '',
    remark: draft.remark || '',
    userNote: '',
  });
  Object.assign(originalForm, {
    warehouseId: draft.warehouseId,
    expectedArrivalDate: draft.expectedArrivalDate || '',
    remark: draft.remark || '',
  });
}

/** 修改：以单据详情为底，再用模型给的新值覆盖。 */
async function loadExistingOrder(draft: PurchaseDraftHeader) {
  const orderId = draft.purchaseOrderId;
  if (!orderId) throw new Error('缺少要修改的采购单');
  const detail = await getPurchaseOrderDetail(orderId);
  orderVersion.value = detail.version;
  existingOrderNo.value = detail.purchaseNo;
  existingOrderStatus.value = detail.status;
  supplierId.value = detail.supplierId;
  supplierLabel.value = `${detail.supplierCode} ${detail.supplierName}`;
  warehouseLabel.value = detail.warehouseName;
  originalWarehouseLabel.value = detail.warehouseName;
  const baseLines: PurchaseDraftLine[] = detail.items.map(item => ({
    productId: item.productId,
    productCode: item.productCode,
    productName: item.productName,
    unitName: item.unitName,
    quantityPrecision: item.quantityPrecision,
    supplierProductId: item.supplierProductId,
    latestPurchasePrice: null,
    minOrderQty: 0,
    quantity: item.quantity,
    unitPrice: item.unitPrice,
    remark: item.remark || '',
  }));
  lines.value = await applyModelItems(detail.supplierId, baseLines, draft.items);
  originalLines.value = lines.value.map(line => ({ ...line }));
  Object.assign(form, {
    warehouseId: draft.warehouseId || detail.warehouseId,
    expectedArrivalDate: draft.expectedArrivalDate || detail.expectedArrivalDate || '',
    remark: draft.remark ?? detail.remark ?? '',
    userNote: '',
  });
  Object.assign(originalForm, {
    warehouseId: form.warehouseId,
    expectedArrivalDate: form.expectedArrivalDate,
    remark: form.remark,
  });
  // 修改场景直接进入编辑态。
  mode.value = 'edit';
}

/** 模型给的明细覆盖单据明细：保留供货关系和精度，按产品匹配。 */
async function applyModelItems(supplierId: string, baseLines: PurchaseDraftLine[], items: PurchaseDraftHeader['items']) {
  if (!items.length) {
    return baseLines;
  }
  return Promise.all(items.map(async item => {
    const existing = baseLines.find(line => line.productId === item.productId);
    if (existing) {
      return { ...existing, quantity: item.quantity, unitPrice: item.unitPrice ?? existing.unitPrice, remark: item.remark || '' };
    }
    const found = await findDraftLine(supplierId, item.productId).catch(() => null);
    if (found) {
      return { ...found, quantity: item.quantity, unitPrice: item.unitPrice ?? found.unitPrice, remark: item.remark || '' };
    }
    return {
      productId: item.productId, productCode: '', productName: item.productId, unitName: '',
      quantityPrecision: 0, supplierProductId: null, latestPurchasePrice: null, minOrderQty: 0,
      quantity: item.quantity, unitPrice: item.unitPrice, remark: item.remark || '',
    } satisfies PurchaseDraftLine;
  }));
}

/** 清空全部临时状态，不保留上一次的编辑内容。 */
function resetState() {
  mode.value = 'readonly';
  loadError.value = '';
  supplierLabel.value = '';
  existingOrderNo.value = '';
  existingOrderStatus.value = '';
  warehouseLabel.value = '';
  originalWarehouseLabel.value = '';
  lines.value = [];
  originalLines.value = [];
  rejectOpen.value = false;
  rejectReasons.value = [];
  rejectNote.value = '';
  rejectError.value = '';
  confirmState.open = false;
  resetExecutionState();
  Object.keys(errors).forEach(key => delete errors[key]);
}

/** 清空服务端执行状态，切换草稿或重新加载时避免沿用上一个草稿的已创建标记。 */
function resetExecutionState() {
  executionNotice.value = '';
  createRetryLocked.value = false;
  pendingRetry.value = null;
  retryMode.value = 'APPROVE';
  Object.assign(serverExecution, {
    executed: false,
    confirmationStatus: '',
    purchaseOrderId: '',
    orderNo: '',
    orderStatus: '',
  });
}

/** 读取服务端执行回执与 AI 确认状态；读取失败不阻塞正常确认流程。 */
async function loadExecutionState() {
  const request = props.request;
  if (!request || isUpdate.value) return;
  try {
    const execution = await getPurchaseDraftExecution(props.conversationId, request);
    applyServerExecution(execution.executed, execution.confirmationStatus, execution.purchaseOrderId,
      execution.orderNo, execution.orderStatus);
    if (execution.executed && execution.finalParams) {
      await applyExecutionParams(execution.finalParams);
    }
  } catch {
    // 查询接口不可用时保持正常确认流程，提交仍由服务端幂等保护。
  }
}

/** 把服务端执行状态同步到弹窗；已创建时进入只读并禁用编辑和驳回。 */
function applyServerExecution(
  executed: boolean,
  confirmationStatus: string,
  purchaseOrderId?: string | null,
  orderNo?: string | null,
  orderStatus?: string | null,
) {
  if (!executed) {
    const status = confirmationStatus || '';
    resetExecutionState();
    // 未创建但已有终态（驳回/作废/失败/失效）时保留状态并锁定操作，不能恢复成待确认。
    if (status && status !== 'PENDING') {
      Object.assign(serverExecution, {
        executed: false,
        confirmationStatus: status,
        purchaseOrderId: '',
        orderNo: '',
        orderStatus: '',
      });
      mode.value = 'readonly';
    }
    return;
  }
  Object.assign(serverExecution, {
    executed: true,
    confirmationStatus: confirmationStatus || 'PENDING',
    purchaseOrderId: purchaseOrderId || '',
    orderNo: orderNo || '',
    orderStatus: orderStatus || '',
  });
  executionNotice.value = '';
  pendingRetry.value = null;
  createRetryLocked.value = false;
  mode.value = 'readonly';
}

/** 刷新后已创建：用回执里的真实业务参数覆盖界面，避免继续展示模型原始草稿。 */
async function applyExecutionParams(params: Record<string, unknown>) {
  if (typeof params.supplierId === 'string' && params.supplierId && params.supplierId !== supplierId.value) {
    supplierId.value = params.supplierId;
    const supplier = await getSupplierDetail(params.supplierId).catch(() => null);
    supplierLabel.value = supplier ? `${supplier.supplierCode} ${supplier.supplierName}` : `供应商 ${params.supplierId}`;
  }
  if (typeof params.warehouseId === 'string' && params.warehouseId) {
    form.warehouseId = params.warehouseId;
    const warehouse = await getWarehouseDetail(form.warehouseId, { skipPageLoading: true }).catch(() => null);
    if (warehouse) {
      warehouseLabel.value = warehouse.warehouseName;
      originalWarehouseLabel.value = warehouse.warehouseName;
    }
  }
  if ('expectedArrivalDate' in params) {
    form.expectedArrivalDate = typeof params.expectedArrivalDate === 'string' ? params.expectedArrivalDate : '';
  }
  if ('remark' in params) {
    form.remark = typeof params.remark === 'string' ? params.remark : '';
  }
  const rawItems = Array.isArray(params.items) ? params.items : [];
  if (!rawItems.length) return;
  const nextLines = await Promise.all(rawItems.map(async raw => {
    if (!raw || typeof raw !== 'object') return null;
    const item = raw as Record<string, unknown>;
    const productId = typeof item.productId === 'string' ? item.productId : '';
    if (!productId) return null;
    const existing = lines.value.find(line => line.productId === productId);
    const base = existing || (supplierId.value
      ? await findDraftLine(supplierId.value, productId).catch(() => null)
      : null) || {
      productId, productCode: '', productName: productId, unitName: '', quantityPrecision: 0,
      supplierProductId: null, latestPurchasePrice: null, minOrderQty: 0,
      quantity: 1, unitPrice: null, remark: '',
    } satisfies PurchaseDraftLine;
    const quantity = item.quantity === undefined || item.quantity === null ? base.quantity : Number(item.quantity);
    const unitPrice = item.unitPrice === undefined || item.unitPrice === null ? base.unitPrice : Number(item.unitPrice);
    return {
      ...base,
      quantity: Number.isFinite(quantity) ? quantity : base.quantity,
      unitPrice: Number.isFinite(unitPrice) ? unitPrice : base.unitPrice,
      remark: typeof item.remark === 'string' ? item.remark : '',
    } satisfies PurchaseDraftLine;
  }));
  const applied = nextLines.filter((line): line is PurchaseDraftLine => Boolean(line));
  if (!applied.length) return;
  lines.value = applied;
  originalLines.value = applied.map(line => ({ ...line }));
  Object.assign(originalForm, {
    warehouseId: form.warehouseId,
    expectedArrivalDate: form.expectedArrivalDate,
    remark: form.remark,
  });
}

/** 等待指定毫秒，用于确认结果未知时的短退避重试。 */
function wait(ms: number) {
  return new Promise(resolve => window.setTimeout(resolve, ms));
}

/** 是否属于结果未知的异常：网络断开、超时或 5xx；明确业务错误不重试。 */
function isOutcomeUnknown(error: unknown) {
  const value = error as { isAxiosError?: boolean; response?: { status?: number } } | null;
  if (!value?.isAxiosError) return false;
  const status = value.response?.status;
  return status === undefined || status >= 500 || status === 408;
}

/** 确认请求自动重试：同一请求本身就是幂等的，结果未知或处理中时短退避重试。 */
async function confirmWithRetry(payload: PurchaseDraftConfirmRequest) {
  const request = props.request;
  if (!request) throw new Error('采购草稿请求不存在');
  let lastError: unknown;
  for (let attempt = 0; attempt < 3; attempt++) {
    try {
      const response = await confirmPurchaseDraftCreate(props.conversationId, request, payload);
      if ((response.outcome === 'PROCESSING' || response.outcome === 'RESULT_UNKNOWN') && attempt < 2) {
        await wait(attempt === 0 ? 800 : 1600);
        continue;
      }
      return response;
    } catch (error) {
      lastError = error;
      if (!isOutcomeUnknown(error) || attempt === 2) {
        throw error;
      }
      await wait(attempt === 0 ? 1000 : 2000);
    }
  }
  throw lastError instanceof Error ? lastError : new Error('采购单确认失败');
}

/** 统一处理确认接口结果：成功才关闭弹窗，已创建但未交回时保留继续入口。 */
async function handleCreateConfirmResponse(response: PurchaseDraftConfirmResponse,
                                           payload?: PurchaseDraftConfirmRequest) {
  const request = props.request;
  if (!request) return;
  if (response.outcome === 'CONFIRMED' || response.outcome === 'ALREADY_CONFIRMED') {
    applyServerExecution(true, 'RESOLVED', response.purchaseOrderId, response.orderNo, response.orderStatus);
    toast.success(response.orderNo ? `采购单 ${response.orderNo} 已创建` : '采购单已创建');
    emit('settled', { conversationId: props.conversationId, callId: request.draftRequestId });
    emit('update:open', false);
    return;
  }
  if (response.outcome === 'REJECTED') {
    pendingRetry.value = null;
    createRetryLocked.value = false;
    toast.success('已驳回采购草稿，AI 将按你的意见调整');
    emit('settled', { conversationId: props.conversationId, callId: request.draftRequestId });
    emit('update:open', false);
    return;
  }
  if (response.outcome === 'FAILED_REPORTED') {
    pendingRetry.value = null;
    createRetryLocked.value = false;
    toast.error(response.message || '采购单创建失败，已交回 AI 调整');
    emit('settled', { conversationId: props.conversationId, callId: request.draftRequestId });
    emit('update:open', false);
    return;
  }
  if (response.outcome === 'BUSINESS_CREATED_CONFIRMATION_PENDING') {
    applyServerExecution(true, 'PENDING', response.purchaseOrderId, response.orderNo, response.orderStatus);
    toast.error(`采购单 ${response.orderNo || ''} 已创建，AI 确认尚未完成，请点击继续交回 AI`);
    return;
  }
  executionNotice.value = response.message || '采购单确认结果尚未确认，请重试确认或刷新查询';
  pendingRetry.value = payload || null;
  retryMode.value = payload?.decision === 'REJECT' ? 'REJECT' : 'APPROVE';
  createRetryLocked.value = true;
  toast.error(executionNotice.value);
}

/** 采购创建确认失败后的统一处理：不把结果未知误报成业务失败，重试保留原始决定。 */
async function handleCreateConfirmError(error: unknown, fallback: string,
                                       payload?: PurchaseDraftConfirmRequest) {
  const message = getApiErrorMessage(error) || fallback;
  await loadExecutionState();
  if (serverExecution.executed || hasTerminalExecutionStatus.value) {
    pendingRetry.value = null;
    createRetryLocked.value = false;
    toast.error(message);
    return;
  }
  if (isOutcomeUnknown(error) && payload) {
    executionNotice.value = payload.decision === 'REJECT'
      ? '驳回结果尚未确认，请重试驳回或刷新查询'
      : '采购单创建结果尚未确认，请重试确认或刷新查询';
    pendingRetry.value = payload;
    retryMode.value = payload.decision === 'REJECT' ? 'REJECT' : 'APPROVE';
    createRetryLocked.value = true;
  } else {
    // 明确业务错误（冲突、权限、确认失效等）允许用户关闭或调整，不锁成反复重试。
    executionNotice.value = message;
    pendingRetry.value = null;
    createRetryLocked.value = false;
  }
  toast.error(executionNotice.value);
}

/** 当前表单的确认参数：补齐供货关系编号和数量精度，供后端直接执行采购创建。 */
function currentConfirmParams() {
  return {
    supplierId: supplierId.value,
    warehouseId: form.warehouseId,
    expectedArrivalDate: form.expectedArrivalDate || null,
    remark: form.remark.trim() || null,
    items: lines.value.map(line => ({
      supplierProductId: line.supplierProductId || '',
      productId: line.productId,
      quantityPrecision: line.quantityPrecision,
      quantity: Number(line.quantity),
      unitPrice: line.unitPrice === null ? null : Number(line.unitPrice),
      remark: line.remark.trim() || null,
    })),
  };
}

/** 采购创建确认（APPROVE）：一次请求由后端完成幂等创建与 AI 恢复。 */
async function submitCreateApprove() {
  const request = props.request;
  if (!request || submitting.value) return;
  const payload: PurchaseDraftConfirmRequest = {
    decision: 'APPROVE',
    userNote: form.userNote.trim() || undefined,
    // 已创建后继续确认只复用服务端回执，不再提交可被误判为修改过的草稿参数。
    params: serverExecution.executed ? undefined : currentConfirmParams(),
  };
  submitting.value = true;
  executionNotice.value = '';
  try {
    const response = await confirmWithRetry(payload);
    await handleCreateConfirmResponse(response, payload);
  } catch (error) {
    await handleCreateConfirmError(error, '采购单确认失败，请稍后重试', payload);
  } finally {
    submitting.value = false;
  }
}

/** 已创建但上次确认未完成时的继续交回入口。 */
async function submitContinueCreate() {
  if (submitting.value) return;
  await submitCreateApprove();
}

/** 重试未确认的操作：严格复用原始决定与参数，驳回重试不会变成批准创建。 */
async function submitRetryPending() {
  const payload = pendingRetry.value;
  if (!payload || submitting.value) return;
  submitting.value = true;
  executionNotice.value = '';
  try {
    const response = await confirmWithRetry(payload);
    await handleCreateConfirmResponse(response, payload);
  } catch (error) {
    await handleCreateConfirmError(error,
      payload.decision === 'REJECT' ? '驳回失败，请稍后重试' : '采购单确认失败，请稍后重试', payload);
  } finally {
    submitting.value = false;
  }
}

/** 进入编辑态；只复制一次原始数据，取消时整体还原。 */
function startEdit() {
  if (busy.value) return;
  mode.value = 'edit';
  Object.keys(errors).forEach(key => delete errors[key]);
}

/** 取消编辑并恢复 AI 生成内容，不记录任何修改。 */
function cancelEdit() {
  mode.value = 'readonly';
  lines.value = originalLines.value.map(line => ({ ...line }));
  warehouseLabel.value = originalWarehouseLabel.value;
  Object.assign(form, originalForm, { userNote: '' });
  Object.keys(errors).forEach(key => delete errors[key]);
}

/** 底部按钮与关闭按钮统一走二次确认，避免误操作。 */
function askConfirm(action: ConfirmAction) {
  if (busy.value) return;
  if (action === 'create') {
    if (!validate()) return;
    Object.assign(confirmState, isUpdate.value
      ? {
          open: true, action, title: '确认保存修改？',
          description: `将保存对采购单的修改，供应商为${supplierLabel.value}，共 ${lines.value.length} 行明细，合计 ${formatMoney(totalAmount.value)}。`,
          confirmText: '确认保存', variant: 'default',
        }
      : {
          open: true, action, title: '确认创建采购单？',
          description: `将按当前内容创建采购单草稿，供应商为${supplierLabel.value}，共 ${lines.value.length} 行明细，合计 ${formatMoney(totalAmount.value)}。`,
          confirmText: '确认创建', variant: 'default',
        });
    return;
  }
  if (action === 'update') {
    if (!validate()) return;
    Object.assign(confirmState, isUpdate.value
      ? {
          open: true, action, title: '保存修改？',
          description: `修改内容将保存到采购单，并把变化和修改说明交回 AI 继续分析。合计 ${formatMoney(totalAmount.value)}。`,
          confirmText: '保存修改', variant: 'default',
        }
      : {
          open: true, action, title: '保存修改并创建？',
          description: `修改内容将随采购单一起提交，并把变化和修改说明交回 AI 继续分析。合计 ${formatMoney(totalAmount.value)}。`,
          confirmText: '保存并创建', variant: 'default',
        });
    return;
  }
  if (action === 'discard') {
    Object.assign(confirmState, {
      open: true, action, title: '取消本次编辑？',
      description: '本次编辑全部取消，恢复为 AI 生成的内容，不会记录。',
      confirmText: '取消编辑', variant: 'warning',
    });
    return;
  }
  Object.assign(confirmState, {
    open: true, action, title: '放弃编辑并关闭？',
    description: '本次编辑全部取消，不会记录；草稿仍保留，可重新打开查看。',
    confirmText: '放弃并关闭', variant: 'warning',
  });
}

/** 执行二次确认选定的动作。 */
function runConfirm() {
  const action = confirmState.action;
  confirmState.open = false;
  if (action === 'discard') {
    cancelEdit();
  } else if (action === 'close') {
    emit('update:open', false);
  } else if (action === 'create') {
    void submitSave();
  } else if (action === 'update') {
    void submitSave();
  }
}

/** 弹窗关闭前拦截编辑态，避免误丢失修改。 */
function handleOpenChange(value: boolean) {
  if (value) {
    emit('update:open', true);
    return;
  }
  if (!isUpdate.value && submitting.value) return;
  if (!readonly.value && !submitting.value) {
    askConfirm('close');
    return;
  }
  emit('update:open', false);
}

/** 保存采购单：创建走新的一次确认接口，修改沿用原两段流程。 */
async function submitSave() {
  const request = props.request;
  if (!request) return;
  if (!isUpdate.value) {
    await submitCreateApprove();
    return;
  }
  submitting.value = true;
  try {
    const note = form.userNote.trim();
    const header = currentHeader();
    const initial = initialHeader();
    // 用户直接确认模型建议时只回“批准”；改了参数或补充说明才回差异和基线。
    const edited = !sameParams(initial, header) || note.length > 0;
    const orderId = request.draft.purchaseOrderId;
    if (!orderId || orderVersion.value === null) {
      throw new Error('采购单信息不完整，请关闭后重新发起');
    }
    const updated = await updatePurchaseOrderFromDraft(orderId, orderVersion.value, header, lines.value);
    await resolvePurchaseDraft(props.conversationId, request, edited
      ? {
          status: 'edited', orderNo: updated.purchaseNo, purchaseOrderId: orderId, orderStatus: updated.status,
          finalParams: header, originalParams: initial, userNote: note,
        }
      : { status: 'updated', orderNo: updated.purchaseNo, purchaseOrderId: orderId, orderStatus: updated.status });
    toast.success(`采购单 ${updated.purchaseNo} 已保存`);
    emit('settled', { conversationId: props.conversationId, callId: request.draftRequestId });
    emit('update:open', false);
  } catch (error) {
    await reportFailure(getApiErrorMessage(error) || '采购单保存失败，请调整后重试');
  } finally {
    submitting.value = false;
  }
}

/** 把创建失败的原因交回模型，让 AI 依据真实约束调整。 */
async function reportFailure(message: string) {
  const request = props.request;
  if (!request) return;
  toast.error(message);
  try {
    const orderId = request.draft.purchaseOrderId || undefined;
    await resolvePurchaseDraft(props.conversationId, request, {
      status: 'failed',
      error: message,
      finalParams: currentHeader(),
      ...(orderId ? { purchaseOrderId: orderId } : {}),
    });
    emit('settled', { conversationId: props.conversationId, callId: request.draftRequestId });
    emit('update:open', false);
  } catch (error) {
    toast.error(getApiErrorMessage(error) || '未能把创建结果交回 AI，请重新发起采购需求');
  }
}

/** 打开驳回面板；驳回说明在确认前不提交。 */
function openReject() {
  if (busy.value) return;
  rejectOpen.value = true;
  rejectReasons.value = [];
  rejectNote.value = '';
  rejectError.value = '';
}

/** 驳回面板本身就是一次明确填写，直接提交，不再叠第三层确认。 */
function askConfirmReject() {
  if (!validateReject()) return;
  void submitReject();
}

/** 驳回规则：选「其他」必须写说明，否则原因与说明至少一项。 */
function validateReject() {
  if (rejectOtherSelected.value && !rejectNote.value.trim()) {
    rejectError.value = '选择「其他」时需要填写补充要求';
    return false;
  }
  if (!rejectReasons.value.length && !rejectNote.value.trim()) {
    rejectError.value = '请选择驳回原因或填写补充要求';
    return false;
  }
  return true;
}

/** 提交驳回结果并把原因交回模型。 */
async function submitReject() {
  const request = props.request;
  if (!request) return;
  if (!isUpdate.value) {
    await submitCreateReject();
    return;
  }
  submitting.value = true;
  try {
    await resolvePurchaseDraft(props.conversationId, request, {
      status: 'rejected',
      ...(existingOrderNo.value ? { orderNo: existingOrderNo.value } : {}),
      ...(request.draft.purchaseOrderId ? { purchaseOrderId: request.draft.purchaseOrderId } : {}),
      reasons: rejectReasons.value,
      suggestion: rejectNote.value.trim(),
    });
    rejectOpen.value = false;
    toast.success('已驳回采购草稿，AI 将按你的意见调整');
    emit('settled', { conversationId: props.conversationId, callId: request.draftRequestId });
    emit('update:open', false);
  } catch (error) {
    rejectError.value = getApiErrorMessage(error) || '驳回失败，请稍后重试';
    toast.error(rejectError.value);
  } finally {
    submitting.value = false;
  }
}

/** 采购创建驳回：和创建确认共用同一会话锁与会话；已创建时由后端拒绝驳回。 */
async function submitCreateReject() {
  if (submitting.value) return;
  const payload: PurchaseDraftConfirmRequest = {
    decision: 'REJECT',
    reasons: rejectReasons.value,
    suggestion: rejectNote.value.trim(),
  };
  submitting.value = true;
  rejectError.value = '';
  try {
    const response = await confirmWithRetry(payload);
    rejectOpen.value = false;
    await handleCreateConfirmResponse(response, payload);
  } catch (error) {
    rejectOpen.value = false;
    await handleCreateConfirmError(error, '驳回失败，请稍后重试', payload);
  } finally {
    submitting.value = false;
  }
}

/** 按现有采购单表单规则校验编辑后的内容。 */
function validate() {
  Object.keys(errors).forEach(key => delete errors[key]);
  if (!form.warehouseId) errors.warehouseId = '请选择入库仓库';
  if (isPastDate(form.expectedArrivalDate)) errors.expectedArrivalDate = '预计到货日期不能早于今天';
  if (form.remark.trim().length > 500) errors.remark = '备注不能超过 500 个字符';
  if (!lines.value.length) errors.items = '请至少保留一行明细';
  lines.value.forEach((line, index) => {
    if (!line.productId) errors[`items.${index}.productId`] = '请选择产品';
    else if (lines.value.some((other, otherIndex) => otherIndex !== index && other.productId === line.productId)) errors[`items.${index}.productId`] = '同一产品不能重复添加';
    if (!line.supplierProductId) errors[`items.${index}.productId`] = '当前供应商未维护该产品的启用供货关系';
    if (!Number.isFinite(Number(line.quantity)) || Number(line.quantity) <= 0) errors[`items.${index}.quantity`] = '采购数量必须大于 0';
    else if (!quantityPrecisionValid(line)) errors[`items.${index}.quantity`] = `数量最多保留 ${line.quantityPrecision} 位小数`;
    if (line.unitPrice === null || line.unitPrice === undefined
      || !Number.isFinite(Number(line.unitPrice))
      || Number(line.unitPrice) < 0 || Number(line.unitPrice) > MAX_SAFE_MONEY) {
      errors[`items.${index}.unitPrice`] = '请填写有效的采购单价';
    } else if (!moneyPrecisionValid(line.unitPrice)) {
      errors[`items.${index}.unitPrice`] = '采购单价最多保留 2 位小数';
    }
    if (line.remark.trim().length > 500) errors[`items.${index}.remark`] = '明细备注不能超过 500 个字符';
    if (line.minOrderQty > 0 && Number(line.quantity) < line.minOrderQty) errors[`items.${index}.quantity`] = `该产品最小起订量为 ${line.minOrderQty}`;
  });
  const keys = Object.keys(errors);
  if (keys.length) toast.error(errors[keys[0]]);
  return keys.length === 0;
}

/** 判断数量小数位是否符合产品精度。 */
function quantityPrecisionValid(line: PurchaseDraftLine) {
  const decimal = String(line.quantity).split('.')[1] || '';
  return decimal.length <= line.quantityPrecision;
}

/** 采购单价最多保留两位小数，空值已在前面单独拦截。 */
function moneyPrecisionValid(value: number) {
  const text = String(value);
  if (text.includes('e') || text.includes('E')) return false;
  const decimal = text.split('.')[1] || '';
  return decimal.length <= 2;
}

/** 数量步长跟随产品精度，避免离散单位产生多余小数。 */
function quantityStep(line: PurchaseDraftLine) {
  return line.quantityPrecision <= 0 ? '1' : `0.${'0'.repeat(Math.max(line.quantityPrecision - 1, 0))}1`;
}

/** 编辑时切换产品：重新读取供货关系并回填名称、单位、精度与参考价。 */
async function selectLineProduct(line: PurchaseDraftLine, value: string | number) {
  const productId = String(value);
  line.productId = productId;
  delete errors[`items.${lines.value.indexOf(line)}.productId`];
  const supplier = supplierId.value;
  if (!supplier || !productId) return;
  const resolved = await findDraftLine(supplier, productId).catch(() => null);
  if (!resolved) {
    line.supplierProductId = null;
    toast.error('当前供应商未维护该产品的启用供货关系');
    return;
  }
  line.supplierProductId = resolved.supplierProductId;
  line.productCode = resolved.productCode;
  line.productName = resolved.productName;
  line.unitName = resolved.unitName;
  line.quantityPrecision = resolved.quantityPrecision;
  line.latestPurchasePrice = resolved.latestPurchasePrice;
  line.minOrderQty = resolved.minOrderQty;
  line.unitPrice = resolved.unitPrice;
}

/** 删除一行明细；至少保留一行由提交校验兜底。 */
function removeLine(index: number) {
  lines.value.splice(index, 1);
  Object.keys(errors).forEach(key => delete errors[key]);
}

/** 新增一行空白明细，由用户选择产品。 */
function addLine() {
  lines.value.push({
    productId: '', productCode: '', productName: '', unitName: '', quantityPrecision: 0,
    supplierProductId: null, latestPurchasePrice: null, minOrderQty: 0, quantity: 1, unitPrice: null, remark: '',
  });
}

/** 切换仓库后按编号回填名称，避免只显示编号。 */
async function selectWarehouse(value: string | number) {
  const warehouseId = String(value);
  form.warehouseId = warehouseId;
  delete errors.warehouseId;
  const warehouse = await getWarehouseDetail(warehouseId, { skipPageLoading: true }).catch(() => null);
  if (warehouse) {
    warehouseLabel.value = warehouse.warehouseName;
  }
}

/** 仓库下拉只列出启用仓库，与采购单表单一致。 */
async function fetchWarehouseOptions(keyword: string) {
  const warehouses = await listEnabledWarehouseOptions(keyword, 10);
  return warehouses.map(item => ({ value: item.value, label: item.label }));
}

/** 供应商由 AI 指定且不可更换，下拉不提供候选。 */
async function emptyOptions() {
  return [];
}

/** 产品下拉限定当前供应商的启用供货产品。 */
async function fetchProductOptions(keyword: string) {
  const supplier = supplierId.value;
  if (!supplier) return [];
  return searchDraftSupplierProducts(supplier, keyword);
}

/** 当前表单对应的业务参数，扣掉前端派生字段后交回模型。 */
function currentHeader(): PurchaseDraftHeader {
  return {
    supplierId: supplierId.value,
    warehouseId: form.warehouseId,
    expectedArrivalDate: form.expectedArrivalDate || null,
    remark: form.remark.trim() || null,
    items: lines.value.map(line => ({
      productId: line.productId,
      quantity: Number(line.quantity),
      unitPrice: line.unitPrice === null ? null : Number(line.unitPrice),
      remark: line.remark.trim() || null,
    })),
  };
}

/** 卡片打开时的业务参数；用户是否改过参数以它为基线。 */
function initialHeader(): PurchaseDraftHeader {
  return {
    supplierId: supplierId.value,
    warehouseId: originalForm.warehouseId,
    expectedArrivalDate: originalForm.expectedArrivalDate || null,
    remark: originalForm.remark.trim() || null,
    items: originalLines.value.map(line => ({
      productId: line.productId,
      quantity: Number(line.quantity),
      unitPrice: line.unitPrice === null ? null : Number(line.unitPrice),
      remark: line.remark.trim() || null,
    })),
  };
}

/** 参数是否完全一致；字段顺序固定，直接按序列化结果判断。 */
function sameParams(left: PurchaseDraftHeader, right: PurchaseDraftHeader) {
  return JSON.stringify(left) === JSON.stringify(right);
}

/** 明细行小计。 */
function lineAmount(line: PurchaseDraftLine) {
  return Number(line.quantity || 0) * Number(line.unitPrice || 0);
}

/** 单据状态编码转中文，仅修改态需要展示。 */
function statusLabel(status: string) {
  switch (status) {
    case 'DRAFT': return '草稿';
    case 'SUBMITTED': return '待审核';
    case 'APPROVED': return '待入库';
    case 'PARTIAL_INBOUND': return '部分入库';
    case 'INBOUND_DONE': return '已入库';
    case 'CANCELLED': return '已取消';
    default: return status;
  }
}

/** 金额展示保留两位小数。 */
function formatMoney(value: number) {
  return `￥${value.toFixed(2)}`;
}
</script>

<template>
  <Dialog :open="props.open" @update:open="handleOpenChange">
    <DialogContent
      placement="app-content"
      :inert="confirmState.open || rejectOpen ? '' : undefined"
      class="order-form-dialog flex h-[min(780px,calc(100dvh-2rem))] max-h-[calc(100dvh-2rem)] flex-col overflow-hidden sm:max-w-6xl"
      data-purchase-draft-dialog
    >
      <DialogHeader>
        <DialogTitle>{{ isUpdate ? 'AI 采购单修改' : 'AI 采购草稿' }}</DialogTitle>
        <DialogDescription>{{ dialogDescription }}</DialogDescription>
      </DialogHeader>

      <DialogScrollArea>
        <div v-if="loading" class="flex h-40 items-center justify-center text-sm text-muted-foreground">正在读取草稿…</div>
        <div v-else-if="loadError" class="rounded-md border border-destructive/40 bg-destructive/5 px-4 py-3 text-sm text-destructive">{{ loadError }}</div>
        <div v-else class="space-y-4 p-1">
          <div
            v-if="serverExecution.executed || serverExecution.confirmationStatus || executionNotice"
            data-purchase-draft-execution
            class="rounded-md border border-amber-300 bg-amber-50 px-4 py-3 text-sm text-amber-900"
          >
            <p class="font-medium">{{ serverNotice }}</p>
          </div>
          <div class="grid grid-cols-3 gap-3 rounded-md border border-border bg-muted/30 p-3 text-sm max-md:grid-cols-1">
            <template v-if="hasTerminalExecutionStatus">
              <div><span class="text-muted-foreground">采购单号</span><div class="mt-1 font-medium">{{ serverExecution.confirmationStatus === 'UNKNOWN' ? '待核实' : '未创建' }}</div></div>
              <div><span class="text-muted-foreground">确认状态</span><div class="mt-1 font-medium">{{ terminalLabel }}</div></div>
              <div><span class="text-muted-foreground">草稿来源</span><div class="mt-1 font-medium">AI 生成</div></div>
            </template>
            <template v-else>
              <div><span class="text-muted-foreground">采购单号</span><div class="mt-1 font-medium">{{ isUpdate ? (existingOrderNo || '读取中…') : (serverExecution.executed && serverExecution.orderNo ? serverExecution.orderNo : '创建后自动生成') }}</div></div>
              <div><span class="text-muted-foreground">订单状态</span><div class="mt-1 font-medium">{{ isUpdate ? (existingOrderStatus ? statusLabel(existingOrderStatus) : '读取中…') : (serverExecution.executed ? statusLabel(serverExecution.orderStatus || 'DRAFT') : '保存后为草稿') }}</div></div>
              <div><span class="text-muted-foreground">创建来源</span><div class="mt-1 font-medium">{{ isUpdate ? 'AI 修改建议，尚未保存' : (serverExecution.executed ? '已由服务端创建' : 'AI 生成，尚未写入系统') }}</div></div>
            </template>
          </div>

          <div class="grid grid-cols-3 gap-4 max-md:grid-cols-1">
            <div class="space-y-1">
              <Label>供应商 <span v-if="!readonly" class="text-destructive">*</span></Label>
              <RemoteSearchSelect :model-value="supplierId" :selected-label="supplierLabel" :fetch-options="emptyOptions" disabled placeholder="AI 指定的供应商" />
            </div>
            <div class="space-y-1">
              <Label>入库仓库 <span class="text-destructive">*</span></Label>
              <RemoteSearchSelect
                :model-value="form.warehouseId"
                :selected-label="warehouseLabel"
                :fetch-options="fetchWarehouseOptions"
                :disabled="readonly"
                placeholder="请选择仓库"
                search-placeholder="输入仓库编码或名称"
                :invalid="Boolean(errors.warehouseId)"
                @update:model-value="selectWarehouse"
              />
              <p v-if="errors.warehouseId" class="text-xs text-destructive">{{ errors.warehouseId }}</p>
            </div>
            <div class="space-y-1">
              <Label>预计到货</Label>
              <OrderDatePicker v-model="form.expectedArrivalDate" :disabled="readonly" :invalid="Boolean(errors.expectedArrivalDate)" />
              <p v-if="errors.expectedArrivalDate" class="text-xs text-destructive">{{ errors.expectedArrivalDate }}</p>
            </div>
          </div>

          <div class="space-y-1">
            <Label>备注</Label>
            <Textarea v-model="form.remark" rows="2" maxlength="500" :disabled="readonly" />
            <p v-if="errors.remark" class="text-xs text-destructive">{{ errors.remark }}</p>
          </div>

          <div class="rounded-md border border-border">
            <div class="flex min-h-11 items-center justify-between gap-3 border-b border-border px-3">
              <div>
                <strong class="text-sm">采购明细</strong>
                <span class="ml-2 text-xs text-muted-foreground">已选 {{ lines.length }} 项</span>
              </div>
              <Button v-if="!readonly" size="sm" variant="outline" type="button" @click="addLine">添加产品</Button>
            </div>
            <ScrollArea class="w-full">
              <Table class="order-line-table min-w-[860px] table-fixed" data-purchase-draft-items>
                <colgroup>
                  <col class="w-[260px]" /><col class="w-[120px]" /><col class="w-[130px]" />
                  <col class="w-[120px]" /><col class="w-[180px]" /><col v-if="!readonly" class="w-[80px]" />
                </colgroup>
                <TableHeader>
                  <TableRow>
                    <TableHead>产品</TableHead>
                    <TableHead class="text-right">数量</TableHead>
                    <TableHead class="text-right">采购价</TableHead>
                    <TableHead class="text-right">小计</TableHead>
                    <TableHead>明细备注</TableHead>
                    <TableHead v-if="!readonly" class="text-right">操作</TableHead>
                  </TableRow>
                </TableHeader>
                <TableBody>
                  <TableRow v-if="lines.length === 0">
                    <TableCell :colspan="readonly ? 5 : 6" class="h-24 text-center text-sm text-muted-foreground">还没有采购明细</TableCell>
                  </TableRow>
                  <TableRow v-for="(line, index) in lines" v-else :key="`${line.productId}-${index}`">
                    <TableCell class="align-top">
                      <RemoteSearchSelect
                        :model-value="line.productId"
                        :selected-label="line.productCode ? `${line.productCode} ${line.productName}` : ''"
                        :fetch-options="fetchProductOptions"
                        :disabled="readonly"
                        placeholder="请选择产品"
                        search-placeholder="输入产品编码或名称"
                        :invalid="Boolean(errors[`items.${index}.productId`])"
                        @update:model-value="(value: string | number) => selectLineProduct(line, value)"
                      />
                      <p v-if="errors[`items.${index}.productId`]" class="mt-1 text-xs text-destructive">{{ errors[`items.${index}.productId`] }}</p>
                    </TableCell>
                    <TableCell class="align-top">
                      <div class="flex items-center gap-2">
                        <Input v-model.number="line.quantity" type="number" min="0" :step="quantityStep(line)" :disabled="readonly" class="min-w-0 text-right" />
                        <span v-if="line.unitName" class="shrink-0 text-xs text-muted-foreground">{{ line.unitName }}</span>
                      </div>
                      <p v-if="errors[`items.${index}.quantity`]" class="form-error text-center">{{ errors[`items.${index}.quantity`] }}</p>
                    </TableCell>
                    <TableCell class="align-top">
                      <div class="relative">
                        <span class="pointer-events-none absolute left-3 top-1/2 -translate-y-1/2 text-sm text-muted-foreground">￥</span>
                        <Input
                          :model-value="line.unitPrice ?? ''"
                          type="number"
                          min="0"
                          step="0.01"
                          :disabled="readonly"
                          class="price-input pl-8 text-center"
                          @update:model-value="(value: string | number) => (line.unitPrice = value === '' ? null : Number(value))"
                        />
                      </div>
                      <p v-if="errors[`items.${index}.unitPrice`]" class="text-xs text-destructive">{{ errors[`items.${index}.unitPrice`] }}</p>
                    </TableCell>
                    <TableCell class="text-right font-medium tabular-nums">{{ formatMoney(lineAmount(line)) }}</TableCell>
                    <TableCell class="align-top">
                      <Input v-model="line.remark" maxlength="500" :disabled="readonly" placeholder="可选" />
                      <p v-if="errors[`items.${index}.remark`]" class="text-xs text-destructive">{{ errors[`items.${index}.remark`] }}</p>
                    </TableCell>
                    <TableCell v-if="!readonly" class="align-top text-center">
                      <Button variant="ghost" size="sm" class="text-destructive hover:text-destructive" @click="removeLine(index)">删除</Button>
                    </TableCell>
                  </TableRow>
                </TableBody>
              </Table>
            </ScrollArea>
            <div class="flex items-center justify-between gap-3 border-t border-border px-4 py-3 text-sm">
              <span v-if="!hasTerminalExecutionStatus" class="text-muted-foreground">{{ serverExecution.executed ? '当前展示的是采购单创建时的实际明细。' : '创建时系统将重新校验供货关系、数量精度与价格规则' }}</span>
              <span class="shrink-0">草稿金额：<strong class="ml-2 text-sm">{{ formatMoney(totalAmount) }}</strong></span>
            </div>
          </div>

          <div v-if="!readonly" class="space-y-1">
            <Label>修改说明</Label>
            <Textarea v-model="form.userNote" rows="2" maxlength="500" placeholder="可选：说明为什么调整，AI 会结合变化分析影响" />
            <p class="text-xs text-muted-foreground">填写后 AI 能理解调整意图，而不只是看到数字变化。</p>
          </div>
        </div>
      </DialogScrollArea>

      <DialogFooter>
        <template v-if="!isUpdate && hasTerminalExecutionStatus">
          <Button variant="outline" :disabled="busy" @click="handleOpenChange(false)">关闭</Button>
          <Button v-if="canRequeryExecution" variant="outline" :disabled="busy" @click="loadExecutionState()">重新查询</Button>
        </template>
        <template v-else-if="!isUpdate && serverExecution.executed">
          <Button variant="outline" :disabled="busy" @click="handleOpenChange(false)">关闭</Button>
          <Button v-if="serverExecution.confirmationStatus === 'EXPIRED' || serverExecution.confirmationStatus === 'UNKNOWN'" variant="outline" :disabled="busy" @click="loadExecutionState()">重新查询</Button>
          <Button v-if="canContinueCreate" :disabled="busy" @click="submitContinueCreate">{{ submitting ? '交回中…' : '继续交回 AI' }}</Button>
        </template>
        <template v-else-if="!isUpdate && createRetryLocked">
          <Button variant="outline" :disabled="busy" @click="handleOpenChange(false)">关闭</Button>
          <Button :disabled="busy" @click="submitRetryPending">{{ submitting ? '提交中…' : (retryMode === 'REJECT' ? '重试驳回' : '重试确认') }}</Button>
        </template>
        <template v-else-if="readonly">
          <Button variant="outline" class="border-rose-200 bg-rose-50 text-rose-700 hover:border-rose-300 hover:bg-rose-100 hover:text-rose-800" :disabled="busy" @click="openReject">驳回并说明</Button>
          <Button variant="outline" :disabled="busy" @click="startEdit">编辑并补充说明</Button>
          <Button :disabled="busy" @click="askConfirm('create')">{{ isUpdate ? '确认保存' : '确认创建' }}</Button>
        </template>
        <template v-else>
          <Button variant="outline" class="border-rose-200 bg-rose-50 text-rose-700 hover:border-rose-300 hover:bg-rose-100 hover:text-rose-800" :disabled="busy" @click="openReject">驳回并说明</Button>
          <Button variant="outline" :disabled="busy" @click="askConfirm('discard')">取消编辑</Button>
          <Button :disabled="busy" @click="askConfirm('update')">{{ submitting ? '保存中…' : (isUpdate ? '保存修改' : '保存并创建') }}</Button>
        </template>
      </DialogFooter>
    </DialogContent>
  </Dialog>

  <RejectDraftDialog
    :open="rejectOpen"
    title="驳回采购草稿"
    description="说明不合适的地方，AI 会按你的意见重新规划。"
    :options="rejectOptions"
    :reasons="rejectReasons"
    :note="rejectNote"
    :error="rejectError"
    :busy="submitting"
    :note-required="rejectOtherSelected"
    :note-placeholder="rejectOtherSelected ? '选择「其他」时必须说明具体要求' : '例如：希望分两批到货，首批 30 天内'"
    confirm-text="提交驳回"
    confirm-test-id="purchase-draft-reject-confirm"
    data-purchase-draft-reject
    @update:open="rejectOpen = $event"
    @update:reasons="rejectReasons = $event; rejectError = ''"
    @update:note="rejectNote = $event; rejectError = ''"
    @confirm="askConfirmReject"
  />

  <ConfirmDialog
    placement="app-content"
    :open="confirmState.open"
    :title="confirmState.title"
    :description="confirmState.description"
    :confirm-text="confirmState.confirmText"
    cancel-text="取消"
    :variant="confirmState.variant"
    :loading="submitting"
    @update:open="confirmState.open = $event"
    @confirm="runConfirm"
  />
</template>
