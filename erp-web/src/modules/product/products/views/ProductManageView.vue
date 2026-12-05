<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue';
import { useDebounceFn } from '@vueuse/core';
import { toast } from 'vue-sonner';
import { getApiErrorMessage } from '@/api/http';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Badge } from '@/components/ui/badge';
import { Checkbox } from '@/components/ui/checkbox';
import { RadioGroup, RadioGroupItem } from '@/components/ui/radio-group';
import { Textarea } from '@/components/ui/textarea';
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from '@/components/ui/table';
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogScrollArea, DialogTitle } from '@/components/ui/dialog';
import { Tooltip, TooltipContent, TooltipTrigger } from '@/components/ui/tooltip';
import AnchoredSelect from '@/components/common/AnchoredSelect.vue';
import ConfirmDialog from '@/components/common/ConfirmDialog.vue';
import DataTablePagination from '@/components/common/DataTablePagination.vue';
import ListFilterActions from '@/components/common/ListFilterActions.vue';
import ListFilterPanel from '@/components/common/ListFilterPanel.vue';
import ListLoadingOverlay from '@/components/common/ListLoadingOverlay.vue';
import { useTextTableColumns } from '@/shared/composables/use-text-table-columns';
import ListSummaryStrip from '@/components/common/ListSummaryStrip.vue';
import RowActionsMenu from '@/components/common/RowActionsMenu.vue';
import type { RowActionOption } from '@/components/common/RowActionsMenu.vue';
import { useListRefresh } from '@/shared/composables/use-list-refresh';
import { formatQtyByPrecision, matchesQuantityPrecision, quantityStepFor } from '@/shared/utils/qty';
import { listProductCategories } from '../../categories/api';
import type { ProductCategoryListItem } from '../../categories/types';
import {
  batchDeleteProducts,
  batchUpdateProductStatus,
  createProduct,
  deleteProduct,
  listProducts,
  updateProduct,
  updateProductReferencePrice,
  updateProductStatus,
} from '../api';
import type {
  ProductFormPayload,
  ProductListItem,
  ProductQuery,
  ProductReferencePricePayload,
  ProductStatus,
} from '../types';

const PRODUCT_TABLE_COLUMN_COUNT = 10;
const LEGACY_PRODUCT_COLUMN_PREFERENCE_STORAGE_KEY = 'erp.product.products.table-columns.v1';

const statusFilterOptions = [
  { value: 'all', label: '全部状态' },
  { value: 1, label: '启用' },
  { value: 0, label: '停用' },
];
const unitOptions = ['件', '箱', '盒', '包', '瓶', '袋', '罐', '桶', '组', '支', '提', '板', '副', '杯', '把', '卷', '本', '卡', '个', 'kg'];
const uncategorizedValue = '__uncategorized__';
const categoryBadgePalette = [
  'border-sky-200 bg-sky-50 text-sky-700',
  'border-emerald-200 bg-emerald-50 text-emerald-700',
  'border-violet-200 bg-violet-50 text-violet-700',
  'border-amber-200 bg-amber-50 text-amber-700',
  'border-rose-200 bg-rose-50 text-rose-700',
  'border-cyan-200 bg-cyan-50 text-cyan-700',
];

const products = ref<ProductListItem[]>([]);
const pageRoot = ref<HTMLElement | null>(null);
const columnDefinitions = [{ key: 'selection', fixedWidth: 44 }, { key: 'code' }, { key: 'name' }, { key: 'category' }, { key: 'brand' }, { key: 'unit' }, { key: 'prices' }, { key: 'safety' }, { key: 'status' }, { key: 'actions', minWidth: 136 }];
const { columns: measuredWidths, tableWidth: measuredTableWidth } = useTextTableColumns(pageRoot, () => products.value, { definitions: () => columnDefinitions });
const categories = ref<ProductCategoryListItem[]>([]);
const total = ref(0);
const loading = ref(false);
const queryPending = ref(false);
const formSubmitting = ref(false);
const actionSubmitting = ref(false);
const referencePriceSubmitting = ref(false);
const selectedIds = ref<Set<string>>(new Set());
const dialogVisible = ref(false);
const dialogMode = ref<'create' | 'edit'>('create');
const editingProductId = ref('');
const editingProductCode = ref('');
const editingOriginalStatus = ref<ProductStatus>(1);
const referencePriceDialogVisible = ref(false);
const referencePriceTarget = ref<ProductListItem | null>(null);
const referencePriceForm = reactive<ProductReferencePricePayload>({
  referencePurchasePrice: 0,
});
const referencePriceErrors = reactive<Record<string, string>>({});
let fetchSequence = 0;

const query = reactive<ProductQuery>({
  productCode: '', productName: '', brandName: '', barcode: '',
  categoryId: 'all', status: 'all', pageNum: 1, pageSize: 10,
});
const form = reactive<ProductFormPayload>({
  productName: '', categoryId: null, brandName: '', unitName: '件', specification: '', barcode: null,
  quantityPrecision: 0, referencePurchasePrice: 0, referenceSalePrice: 0, safetyStockQty: 0, status: 1, remark: '',
});
// 单位允许历史数据或后续新增口径；当前值不在预置列表时也要能正常显示和保存。
const unitSelectOptions = computed(() => {
  const units = [...unitOptions];
  const current = form.unitName?.trim();
  if (current && !units.includes(current)) units.push(current);
  return units.map(unit => ({ value: unit, label: unit }));
});
const formErrors = reactive<Record<string, string>>({});
const confirmState = reactive({
  open: false, title: '', description: '', confirmText: '',
  variant: 'default' as 'default' | 'destructive' | 'warning',
  onConfirm: (() => {}) as (() => void | Promise<void>),
});

const queryBusy = computed(() => queryPending.value || loading.value);
const enabledCount = computed(() => products.value.filter(item => item.status === 1).length);
const disabledCount = computed(() => products.value.filter(item => item.status === 0).length);
const lowStockConfigCount = computed(() => products.value.filter(item => item.safetyStockQty > 0).length);
const quantityPrecisionOptions = [0, 1, 2].map(value => ({
  value,
  label: value === 0 ? '0 位（仅整数）' : `${value} 位小数`,
}));
const quantityStep = computed(() => quantityStepFor(form.quantityPrecision));

const categoryCount = computed(() => new Set(products.value.map(item => item.categoryId).filter(Boolean)).size);
const summaryItems = computed(() => [
  { key: 'enabled', label: '本页启用', value: enabledCount.value, tone: 'positive' as const },
  { key: 'disabled', label: '本页停用', value: disabledCount.value },
  { key: 'categories', label: '本页分类', value: categoryCount.value },
  { key: 'safety-stock', label: '本页安全库存', value: lowStockConfigCount.value },
]);
const selectedRows = computed(() => products.value.filter(item => selectedIds.value.has(item.productId)));
const allSelected = computed(() => products.value.length > 0 && products.value.every(item => selectedIds.value.has(item.productId)));
const categoryOptions = computed(() => categories.value.map(item => ({
  value: item.categoryId,
  label: buildCategoryPath(item.categoryId),
  disabled: item.status === 0,
})));
const categoryFilterOptions = computed(() => [
  { value: 'all', label: '全部分类' },
  ...categoryOptions.value.map(item => ({ value: item.value, label: item.label })),
]);
const formCategoryValue = computed({
  get: () => form.categoryId || uncategorizedValue,
  set: (value: string | number) => {
    form.categoryId = value === uncategorizedValue ? null : String(value);
  },
});
const formCategoryOptions = computed(() => [
  { value: uncategorizedValue, label: '未分类' },
  ...categoryOptions.value.map(item => ({
    ...item,
    label: `${item.label}${item.disabled ? '（停用）' : ''}`,
  })),
]);

function buildCategoryPath(categoryId: string) {
  const path: string[] = [];
  const visited = new Set<string>();
  let current = categories.value.find(item => item.categoryId === categoryId);
  while (current && !visited.has(current.categoryId)) {
    visited.add(current.categoryId);
    path.unshift(current.categoryName);
    current = current.parentId === '0' ? undefined : categories.value.find(item => item.categoryId === current?.parentId);
  }
  return path.join(' / ');
}

function getCategoryBadgeClass(row: ProductListItem) {
  if (!row.categoryId) return 'border-slate-200 bg-slate-100 text-slate-500';
  const source = row.categoryId || row.categoryName || row.productId;
  let hash = 0;
  for (let index = 0; index < source.length; index += 1) {
    hash = (hash * 31 + source.charCodeAt(index)) % categoryBadgePalette.length;
  }
  return categoryBadgePalette[hash];
}

async function fetchProducts() {
  const sequence = ++fetchSequence;
  loading.value = true;
  try {
    const result = await listProducts({ ...query });
    if (sequence !== fetchSequence) return;
    products.value = result.records;
    total.value = result.total;
    selectedIds.value = new Set();
  } finally {
    if (sequence === fetchSequence) {
      loading.value = false;
      queryPending.value = false;
    }
  }
}

async function fetchCategories() {
  categories.value = await listProductCategories();
}

onMounted(() => {
  try {
    window.localStorage.removeItem(LEGACY_PRODUCT_COLUMN_PREFERENCE_STORAGE_KEY);
  } catch {
    // 浏览器禁用本地存储时无需阻断产品列表，旧偏好也不会再参与渲染。
  }
  fetchCategories();
  fetchProducts();
});

const debouncedSearch = useDebounceFn(() => {
  query.pageNum = 1;
  fetchProducts();
}, 250);
const debouncedPageChange = useDebounceFn((pageNum: number, pageSize: number) => {
  query.pageNum = pageNum;
  query.pageSize = pageSize;
  fetchProducts();
}, 180);

function handleSearch() {
  if (queryBusy.value) return;
  queryPending.value = true;
  debouncedSearch();
}

function handleReset() {
  if (queryBusy.value) return;
  query.productCode = '';
  query.productName = '';
  query.brandName = '';
  query.barcode = '';
  query.categoryId = 'all';
  query.status = 'all';
  query.pageNum = 1;
  queryPending.value = true;
  debouncedSearch();
}

function handlePageChange(pageNum: number) {
  if (queryBusy.value) return;
  queryPending.value = true;
  debouncedPageChange(pageNum, query.pageSize);
}

function handlePageSizeChange(pageSize: number) {
  if (queryBusy.value) return;
  queryPending.value = true;
  debouncedPageChange(1, pageSize);
}

const refreshList = useListRefresh(queryBusy, queryPending, fetchProducts);

function toggleSelectAll(value: boolean | 'indeterminate') {
  selectedIds.value = value === true ? new Set(products.value.map(item => item.productId)) : new Set();
}

function toggleSelect(productId: string, value: boolean | 'indeterminate') {
  const next = new Set(selectedIds.value);
  value === true ? next.add(productId) : next.delete(productId);
  selectedIds.value = next;
}

function resetForm() {
  Object.assign(form, {
    productName: '', categoryId: null, brandName: '', unitName: '件', specification: '', barcode: null,
    quantityPrecision: 0, referenceSalePrice: 0, safetyStockQty: 0, status: 1, remark: '',
  });
  Object.keys(formErrors).forEach(key => delete formErrors[key]);
}

function openCreateDialog() {
  dialogMode.value = 'create';
  editingProductId.value = '';
  editingProductCode.value = '';
  resetForm();
  dialogVisible.value = true;
}

function openEditDialog(row: ProductListItem) {
  dialogMode.value = 'edit';
  editingProductId.value = row.productId;
  editingProductCode.value = row.productCode;
  editingOriginalStatus.value = row.status;
  Object.assign(form, {
    productName: row.productName,
    categoryId: row.categoryId,
    brandName: row.brandName,
    unitName: row.unitName,
    quantityPrecision: row.quantityPrecision,
    specification: row.specification,
    barcode: row.barcode,
    referenceSalePrice: row.referenceSalePrice,
    safetyStockQty: row.safetyStockQty,
    status: row.status,
    remark: row.remark,
  });
  Object.keys(formErrors).forEach(key => delete formErrors[key]);
  dialogVisible.value = true;
}

function validateForm() {
  Object.keys(formErrors).forEach(key => delete formErrors[key]);
  if (!form.productName.trim()) formErrors.productName = '请输入产品名称';
  else if (form.productName.trim().length > 200) formErrors.productName = '产品名称不能超过 200 个字符';
  if (!form.unitName.trim()) formErrors.unitName = '请输入单位名称';
  else if (form.unitName.trim().length > 32) formErrors.unitName = '单位名称不能超过 32 个字符';
  if (!Number.isInteger(form.quantityPrecision) || form.quantityPrecision < 0 || form.quantityPrecision > 2) formErrors.quantityPrecision = '数量小数位必须是 0 到 2 的整数';
  if (form.brandName.trim().length > 100) formErrors.brandName = '品牌名称不能超过 100 个字符';
  if (form.specification.trim().length > 255) formErrors.specification = '规格型号不能超过 255 个字符';
  if ((form.barcode || '').trim().length > 64) formErrors.barcode = '条码不能超过 64 个字符';
  for (const [key, label] of [['referencePurchasePrice', '参考采购价'], ['referenceSalePrice', '参考销售价'], ['safetyStockQty', '安全库存']] as const) {
    if (!Number.isFinite(Number(form[key])) || Number(form[key]) < 0) formErrors[key] = `${label}不能小于 0`;
  }
  if (!formErrors.safetyStockQty && !matchesQuantityPrecision(Number(form.safetyStockQty), form.quantityPrecision)) {
    formErrors.safetyStockQty = `安全库存最多保留 ${form.quantityPrecision} 位小数`;
  }
  if (form.remark.trim().length > 500) formErrors.remark = '备注不能超过 500 个字符';
  const selectedCategory = categories.value.find(item => item.categoryId === form.categoryId);
  if (form.status === 1 && selectedCategory?.status === 0) formErrors.categoryId = '停用分类下不能保存启用产品';
  return Object.keys(formErrors).length === 0;
}

async function submitForm() {
  if (formSubmitting.value || !validateForm()) return;
  const payload: ProductFormPayload = {
    ...form,
    productName: form.productName.trim(),
    brandName: form.brandName.trim(),
    unitName: form.unitName.trim(),
    specification: form.specification.trim(),
    barcode: form.barcode?.trim() || null,
    referencePurchasePrice: Number(form.referencePurchasePrice),
    referenceSalePrice: Number(form.referenceSalePrice),
    safetyStockQty: Number(form.safetyStockQty),
    remark: form.remark.trim(),
  };
  if (dialogMode.value === 'edit' && editingOriginalStatus.value === 1 && payload.status === 0) {
    showConfirm('确认停用产品', productDisableWarning, '确认停用', 'warning', () => persistForm(payload));
    return;
  }
  await persistForm(payload);
}

async function persistForm(payload: ProductFormPayload) {
  if (formSubmitting.value) return;
  formSubmitting.value = true;
  try {
    if (dialogMode.value === 'create') {
      await createProduct(payload);
      toast.success('产品已创建');
    } else {
      await updateProduct(editingProductId.value, payload);
      toast.success('产品已更新');
    }
    dialogVisible.value = false;
    fetchProducts();
  } catch (error) {
    const message = getApiErrorMessage(error);
    if (message) toast.warning(message);
  } finally {
    formSubmitting.value = false;
  }
}

const productDisableWarning = '停用后，该产品不能用于新建采购单或销售单，历史业务数据不受影响。是否继续？';

function showConfirm(title: string, description: string, confirmText: string, variant: 'default' | 'destructive' | 'warning', onConfirm: () => void | Promise<void>) {
  Object.assign(confirmState, { title, description, confirmText, variant, onConfirm, open: true });
}

async function runConfirmAction() {
  if (actionSubmitting.value) return;
  actionSubmitting.value = true;
  try {
    await confirmState.onConfirm();
    confirmState.open = false;
  } finally {
    actionSubmitting.value = false;
  }
}

function handleStatusChange(row: ProductListItem, status: ProductStatus) {
  const action = status === 1 ? '启用' : '停用';
  showConfirm(`${action}产品`, status === 0 ? productDisableWarning : `确认启用「${row.productName}」吗？`, action, status === 0 ? 'warning' : 'default', async () => {
    try {
      await updateProductStatus(row.productId, status);
      toast.success(`产品已${action}`);
      fetchProducts();
    } catch (error) {
      toast.warning(getApiErrorMessage(error));
    }
  });
}

function handleDelete(row: ProductListItem) {
  showConfirm('删除产品', `确认删除「${row.productName}」吗？已被库存或业务单据引用的产品将无法删除。`, '删除', 'destructive', async () => {
    try {
      await deleteProduct(row.productId);
      toast.success('产品已删除');
      fetchProducts();
    } catch (error) {
      toast.warning(getApiErrorMessage(error));
    }
  });
}

/**
 * 打开参考采购价调整对话框(独立于产品编辑,2026-09-25 拆分)。
 */
function openReferencePriceDialog(row: ProductListItem) {
  referencePriceTarget.value = row;
  referencePriceForm.referencePurchasePrice = row.referencePurchasePrice ?? 0;
  Object.keys(referencePriceErrors).forEach(key => delete referencePriceErrors[key]);
  referencePriceDialogVisible.value = true;
}

function validateReferencePrice() {
  Object.keys(referencePriceErrors).forEach(key => delete referencePriceErrors[key]);
  if (!Number.isFinite(Number(referencePriceForm.referencePurchasePrice)) || Number(referencePriceForm.referencePurchasePrice) < 0) {
    referencePriceErrors.referencePurchasePrice = '参考采购价不能小于 0';
  }
  return Object.keys(referencePriceErrors).length === 0;
}

async function submitReferencePrice() {
  if (referencePriceSubmitting.value || !referencePriceTarget.value) return;
  if (!validateReferencePrice()) return;
  referencePriceSubmitting.value = true;
  try {
    await updateProductReferencePrice(referencePriceTarget.value.productId, {
      referencePurchasePrice: Number(referencePriceForm.referencePurchasePrice),
    });
    toast.success('参考采购价已调整,供应商评分已重算');
    referencePriceDialogVisible.value = false;
    fetchProducts();
  } catch (error) {
    const message = getApiErrorMessage(error);
    if (message) toast.warning(message);
  } finally {
    referencePriceSubmitting.value = false;
  }
}

function getRowActions(row: ProductListItem): RowActionOption[] {
  return [
    { key: 'reference-price', label: '调整参考采购价' },
    { key: 'toggle-status', label: row.status === 1 ? '停用产品' : '启用产品' },
    { key: 'delete', label: '删除产品', variant: 'destructive', separated: true },
  ];
}

function handleRowAction(row: ProductListItem, actionKey: string) {
  if (actionSubmitting.value) return;
  if (actionKey === 'reference-price') {
    referencePriceTarget.value = row;
    openReferencePriceDialog(row);
  }
  if (actionKey === 'toggle-status') handleStatusChange(row, row.status === 1 ? 0 : 1);
  if (actionKey === 'delete') handleDelete(row);
}

function handleBatchStatus(status: ProductStatus) {
  if (!selectedIds.value.size) return;
  const action = status === 1 ? '启用' : '停用';
  showConfirm(`批量${action}`, status === 0 ? productDisableWarning : `确认启用已选的 ${selectedIds.value.size} 个产品吗？`, action, status === 0 ? 'warning' : 'default', async () => {
    try {
      await batchUpdateProductStatus({ productIds: [...selectedIds.value], status });
      toast.success(`已批量${action}`);
      fetchProducts();
    } catch (error) {
      toast.warning(getApiErrorMessage(error));
    }
  });
}

function handleBatchDelete() {
  if (!selectedIds.value.size) return;
  showConfirm('批量删除', `确认删除已选的 ${selectedIds.value.size} 个产品吗？存在业务引用时整批操作将被拒绝。`, '删除', 'destructive', async () => {
    try {
      await batchDeleteProducts({ productIds: [...selectedIds.value] });
      toast.success('产品已批量删除');
      fetchProducts();
    } catch (error) {
      toast.warning(getApiErrorMessage(error));
    }
  });
}

function formatMoney(value: number) {
  return `¥${value.toFixed(2)}`;
}

</script>

<template>
  <section ref="pageRoot" class="page-shell space-y-4 purchase-pilot-page catalog-pilot-page product-master-pilot-page" :data-list-page-size="query.pageSize">
    <div class="page-heading">
      <div>
        <h1 class="page-title">产品档案</h1>
        <p class="page-description">维护采购、销售与库存共同使用的产品主数据</p>
      </div>
    </div>

    <ListSummaryStrip :items="summaryItems" aria-label="产品档案数据汇总" />

    <ListFilterPanel layout="content" aria-label="产品档案筛选">
        <div class="space-y-1" data-filter-size="standard"><Label class="text-xs">产品编码</Label><Input v-model="query.productCode" placeholder="如 P000001" @keyup.enter="handleSearch" /></div>
        <div class="space-y-1" data-filter-size="standard"><Label class="text-xs">产品名称</Label><Input v-model="query.productName" placeholder="请输入产品名称" @keyup.enter="handleSearch" /></div>
        <div class="space-y-1" data-filter-size="standard"><Label class="text-xs">产品分类</Label><AnchoredSelect v-model="query.categoryId" :options="categoryFilterOptions" placeholder="全部分类" /></div>
        <div class="space-y-1" data-filter-size="compact"><Label class="text-xs">状态</Label><AnchoredSelect v-model="query.status" :options="statusFilterOptions" placeholder="全部状态" /></div>
        <div class="space-y-1" data-filter-size="standard"><Label class="text-xs">品牌名称</Label><Input v-model="query.brandName" placeholder="请输入品牌名称" @keyup.enter="handleSearch" /></div>
        <div class="space-y-1" data-filter-size="standard"><Label class="text-xs">产品条码</Label><Input v-model="query.barcode" placeholder="请输入完整条码" @keyup.enter="handleSearch" /></div>
        <template #actions>
          <ListFilterActions :busy="queryBusy" @query="handleSearch" @reset="handleReset" />
        </template>
    </ListFilterPanel>

    <div class="data-panel relative purchase-list-body">
      <ListLoadingOverlay :visible="queryBusy" :initial-delay="0" />
      <div class="table-toolbar">
        <div class="table-toolbar__title"><strong class="text-sm">产品列表</strong><span class="text-xs" :class="selectedIds.size ? 'text-primary' : 'text-muted-foreground'">已选 {{ selectedIds.size }} 项</span></div>
        <div class="table-toolbar__actions">
          <Tooltip><TooltipTrigger as-child><span class="inline-flex"><Button size="sm" :disabled="formSubmitting || actionSubmitting" @click="openCreateDialog">新增产品</Button></span></TooltipTrigger><TooltipContent>创建产品主数据</TooltipContent></Tooltip>
          <Tooltip><TooltipTrigger as-child><span class="inline-flex"><Button size="sm" variant="outline" :disabled="!selectedIds.size || actionSubmitting" @click="handleBatchStatus(1)">批量启用</Button></span></TooltipTrigger><TooltipContent>{{ selectedIds.size ? '启用已选产品' : '请先选择产品' }}</TooltipContent></Tooltip>
          <Tooltip><TooltipTrigger as-child><span class="inline-flex"><Button size="sm" variant="outline" :disabled="!selectedIds.size || actionSubmitting" @click="handleBatchStatus(0)">批量停用</Button></span></TooltipTrigger><TooltipContent>{{ selectedIds.size ? '停用已选产品' : '请先选择产品' }}</TooltipContent></Tooltip>
          <Tooltip><TooltipTrigger as-child><span class="inline-flex"><Button size="sm" variant="destructive" :disabled="!selectedIds.size || actionSubmitting" @click="handleBatchDelete">删除</Button></span></TooltipTrigger><TooltipContent>{{ selectedIds.size ? '删除未被业务引用的产品' : '请先选择产品' }}</TooltipContent></Tooltip>
          <Tooltip><TooltipTrigger as-child><span class="inline-flex"><Button size="sm" variant="outline" :disabled="queryBusy" @click="refreshList">刷新</Button></span></TooltipTrigger><TooltipContent>重新加载产品列表</TooltipContent></Tooltip>
        </div>
      </div>

      <Table class="product-products-table business-data-table table-fixed" :style="{ '--purchase-table-width': `${measuredTableWidth}px` }" :inert="queryBusy ? '' : undefined" scroll-label="产品档案列表">
          <colgroup><col v-for="(width, index) in measuredWidths" :key="columnDefinitions[index]?.key" :style="{ width: `${width}px` }" /></colgroup>
          <TableHeader><TableRow>
            <TableHead data-table-sticky-edge="start"><Checkbox :model-value="allSelected" @update:model-value="toggleSelectAll" /></TableHead><TableHead data-product-code-column>产品编码</TableHead><TableHead>产品名称</TableHead><TableHead>分类</TableHead><TableHead>品牌 / 规格</TableHead><TableHead>单位</TableHead><TableHead>参考价格</TableHead><TableHead>安全库存</TableHead><TableHead>状态</TableHead><TableHead class="text-center" data-table-sticky-edge="end">操作</TableHead>
          </TableRow></TableHeader>
          <TableBody>
            <TableRow v-if="products.length === 0"><TableCell :colspan="PRODUCT_TABLE_COLUMN_COUNT" class="h-28 text-center text-muted-foreground">暂无数据</TableCell></TableRow>
            <TableRow v-for="row in products" v-else :key="row.productId" class="group">
              <TableCell data-table-sticky-edge="start"><Checkbox :model-value="selectedIds.has(row.productId)" @update:model-value="toggleSelect(row.productId, $event)" /></TableCell>
              <TableCell data-product-code-column><code class="rounded bg-muted px-1.5 py-1 text-xs font-medium">{{ row.productCode }}</code></TableCell>
              <TableCell><div class="flex min-w-0 flex-col"><span class="truncate font-medium" :title="row.productName">{{ row.productName }}</span><span class="truncate text-xs text-muted-foreground" :title="row.barcode || '暂无条码'">{{ row.barcode || '暂无条码' }}</span></div></TableCell>
              <TableCell><Badge variant="outline" class="max-w-full" :class="getCategoryBadgeClass(row)"><span class="truncate" :title="row.categoryName || '未分类'">{{ row.categoryName || '未分类' }}</span></Badge></TableCell>
              <TableCell><div class="flex min-w-0 flex-col"><span class="truncate" :title="row.brandName || '无品牌'">{{ row.brandName || '无品牌' }}</span><span class="truncate text-xs text-muted-foreground" :title="row.specification || '无规格'">{{ row.specification || '无规格' }}</span></div></TableCell>
              <TableCell>{{ row.unitName }}</TableCell>
              <TableCell><div class="flex flex-col whitespace-nowrap text-xs"><span>采 {{ formatMoney(row.referencePurchasePrice) }}</span><span class="text-muted-foreground">销 {{ formatMoney(row.referenceSalePrice) }}</span></div></TableCell>
              <TableCell>{{ formatQtyByPrecision(row.safetyStockQty, row.quantityPrecision) }}</TableCell>
              <TableCell><Badge variant="outline" :class="row.status === 1 ? 'border-emerald-200 bg-emerald-50 text-emerald-700' : 'border-slate-200 bg-slate-100 text-slate-500'">{{ row.status === 1 ? '启用' : '停用' }}</Badge></TableCell>
              <TableCell class="text-center" data-table-sticky-edge="end"><div class="inline-flex flex-nowrap items-center justify-center gap-1 whitespace-nowrap"><Button size="sm" variant="ghost" :disabled="actionSubmitting" @click="openEditDialog(row)">编辑</Button><RowActionsMenu :actions="getRowActions(row)" :disabled="actionSubmitting" :label="`更多 ${row.productCode} 操作`" trigger-text="更多" @select="handleRowAction(row, $event)" /></div></TableCell>
            </TableRow>
          </TableBody>
      </Table>

      <DataTablePagination :total="total" :page-num="query.pageNum" :page-size="query.pageSize" :loading="queryBusy" @update:page-num="handlePageChange" @update:page-size="handlePageSizeChange" />
    </div>

    <Dialog v-model:open="dialogVisible">
      <DialogContent data-master-form-dialog placement="app-content" style="--master-dialog-width: 900px; --master-dialog-height: 760px" :inert="confirmState.open ? '' : undefined" class="flex h-[min(720px,calc(100dvh-2rem))] max-h-[calc(100dvh-2rem)] flex-col overflow-hidden sm:max-w-[760px]">
        <DialogHeader><DialogTitle>{{ dialogMode === 'create' ? '新增产品' : '编辑产品' }}</DialogTitle><DialogDescription>产品档案将被采购、销售和库存业务共同引用，请准确维护主数据。</DialogDescription></DialogHeader>
        <DialogScrollArea>
          <div class="grid grid-cols-2 gap-4 py-2 max-sm:grid-cols-1">
            <div class="space-y-1"><Label>产品编码</Label><Input data-product-code-display :model-value="dialogMode === 'create' ? '保存后由系统生成' : editingProductCode" readonly class="bg-muted/55 text-muted-foreground" /><p class="text-xs text-muted-foreground">系统生成，创建后不可修改</p></div>
            <div class="space-y-1"><Label>产品名称 <span class="text-destructive">*</span></Label><Input v-model="form.productName" maxlength="200" placeholder="请输入产品名称" :aria-invalid="Boolean(formErrors.productName)" /><p v-if="formErrors.productName" class="text-xs text-destructive">{{ formErrors.productName }}</p></div>
            <div class="space-y-1"><Label>产品分类</Label><AnchoredSelect v-model="formCategoryValue" :options="formCategoryOptions" placeholder="请选择分类" :invalid="Boolean(formErrors.categoryId)" /><p v-if="formErrors.categoryId" class="text-xs text-destructive">{{ formErrors.categoryId }}</p></div>
            <div class="space-y-1"><Label>品牌名称</Label><Input v-model="form.brandName" maxlength="100" placeholder="请输入品牌名称" :aria-invalid="Boolean(formErrors.brandName)" /><p v-if="formErrors.brandName" class="text-xs text-destructive">{{ formErrors.brandName }}</p></div>
            <div class="space-y-1"><Label>单位名称 <span class="text-destructive">*</span></Label><AnchoredSelect v-model="form.unitName" :options="unitSelectOptions" :invalid="Boolean(formErrors.unitName)" /><p v-if="formErrors.unitName" class="text-xs text-destructive">{{ formErrors.unitName }}</p></div>
            <div class="space-y-1"><Label>数量小数位 <span class="text-destructive">*</span></Label><AnchoredSelect v-model="form.quantityPrecision" :options="quantityPrecisionOptions" :invalid="Boolean(formErrors.quantityPrecision)" /><p class="text-xs" :class="formErrors.quantityPrecision ? 'text-destructive' : 'text-muted-foreground'">{{ formErrors.quantityPrecision || '箱、瓶、个等不可拆分单位选择 0；重量、长度单位按业务设置。' }}</p></div>
            <div class="space-y-1"><Label>规格型号</Label><Input v-model="form.specification" maxlength="255" placeholder="请输入规格型号" :aria-invalid="Boolean(formErrors.specification)" /><p v-if="formErrors.specification" class="text-xs text-destructive">{{ formErrors.specification }}</p></div>
            <div class="space-y-1"><Label>产品条码</Label><Input :model-value="form.barcode || ''" maxlength="64" placeholder="请输入条码" :aria-invalid="Boolean(formErrors.barcode)" @update:model-value="form.barcode = String($event) || null" /><p v-if="formErrors.barcode" class="text-xs text-destructive">{{ formErrors.barcode }}</p></div>
            <div class="space-y-1"><Label>安全库存</Label><Input v-model.number="form.safetyStockQty" type="number" min="0" :step="quantityStep" :aria-invalid="Boolean(formErrors.safetyStockQty)" /><p v-if="formErrors.safetyStockQty" class="text-xs text-destructive">{{ formErrors.safetyStockQty }}</p></div>
            <div v-if="dialogMode === 'create'" class="space-y-1"><Label>参考采购价 <span class="text-destructive">*</span></Label><div class="relative"><span data-currency-prefix class="pointer-events-none absolute inset-y-0 left-3 flex items-center text-sm text-muted-foreground">￥</span><Input v-model.number="form.referencePurchasePrice" class="pl-8" type="number" min="0" step="0.01" :aria-invalid="Boolean(formErrors.referencePurchasePrice)" /></div><p v-if="formErrors.referencePurchasePrice" class="text-xs text-destructive">{{ formErrors.referencePurchasePrice }}</p><p class="text-xs text-muted-foreground">参考采购价变更需通过"更多"内的调整入口</p></div>
            <div class="space-y-1"><Label>参考销售价</Label><div class="relative"><span data-currency-prefix class="pointer-events-none absolute inset-y-0 left-3 flex items-center text-sm text-muted-foreground">￥</span><Input v-model.number="form.referenceSalePrice" class="pl-8" type="number" min="0" step="0.01" :aria-invalid="Boolean(formErrors.referenceSalePrice)" /></div><p v-if="formErrors.referenceSalePrice" class="text-xs text-destructive">{{ formErrors.referenceSalePrice }}</p></div>
            <div class="col-span-2 space-y-1 max-sm:col-span-1"><Label>启用状态 <span class="text-destructive">*</span></Label><RadioGroup :model-value="String(form.status)" class="flex gap-5" @update:model-value="form.status = Number($event) as ProductStatus"><div class="flex items-center gap-2"><RadioGroupItem id="product-status-1" value="1" /><Label for="product-status-1" class="cursor-pointer font-normal">启用</Label></div><div class="flex items-center gap-2"><RadioGroupItem id="product-status-0" value="0" /><Label for="product-status-0" class="cursor-pointer font-normal">停用</Label></div></RadioGroup></div>
            <div class="col-span-2 space-y-1 max-sm:col-span-1"><Label>备注</Label><Textarea v-model="form.remark" maxlength="500" rows="3" placeholder="补充产品采购、销售或仓储注意事项" :aria-invalid="Boolean(formErrors.remark)" /><div class="flex justify-between text-xs"><span :class="formErrors.remark ? 'text-destructive' : 'text-muted-foreground'">{{ formErrors.remark || '选填，最多 500 个字符' }}</span><span class="text-muted-foreground">{{ form.remark.length }}/500</span></div></div>
          </div>
        </DialogScrollArea>
        <DialogFooter><Button variant="outline" :disabled="formSubmitting" @click="dialogVisible = false">取消</Button><Button :disabled="formSubmitting" @click="submitForm">{{ formSubmitting ? '保存中...' : '保存' }}</Button></DialogFooter>
      </DialogContent>
    </Dialog>

    <!-- 参考采购价调整对话框(独立于产品编辑,2026-09-25 拆分) -->
    <Dialog v-model:open="referencePriceDialogVisible">
      <DialogContent data-master-form-dialog placement="app-content" style="--master-dialog-width: 480px; --master-dialog-height: 460px" class="sm:max-w-[420px]">
        <DialogHeader>
          <DialogTitle>调整参考采购价</DialogTitle>
          <DialogDescription>
            调整后会触发所有供应该产品的有效供货关系的评分重算,重算失败将整体回滚。
          </DialogDescription>
        </DialogHeader>
        <DialogScrollArea>
        <div v-if="referencePriceTarget" class="space-y-3">
          <div class="rounded-md border bg-muted/40 px-3 py-2 text-xs">
            <div class="flex justify-between gap-2"><span class="text-muted-foreground">产品</span><span>{{ referencePriceTarget.productCode }} {{ referencePriceTarget.productName }}</span></div>
            <div class="mt-1 flex justify-between gap-2"><span class="text-muted-foreground">当前参考采购价</span><span class="font-medium">{{ formatMoney(referencePriceTarget.referencePurchasePrice) }}</span></div>
          </div>
          <div class="space-y-1">
            <Label>新参考采购价 <span class="text-destructive">*</span></Label>
            <div class="relative">
              <span data-currency-prefix class="pointer-events-none absolute inset-y-0 left-3 flex items-center text-sm text-muted-foreground">￥</span>
              <Input
                v-model.number="referencePriceForm.referencePurchasePrice"
                class="pl-8"
                type="number"
                min="0"
                step="0.01"
                :aria-invalid="Boolean(referencePriceErrors.referencePurchasePrice)"
              />
            </div>
            <p v-if="referencePriceErrors.referencePurchasePrice" class="text-xs text-destructive">{{ referencePriceErrors.referencePurchasePrice }}</p>
          </div>
        </div>
        </DialogScrollArea>
        <DialogFooter>
          <Button variant="outline" :disabled="referencePriceSubmitting" @click="referencePriceDialogVisible = false">取消</Button>
          <Button :disabled="referencePriceSubmitting" @click="submitReferencePrice">{{ referencePriceSubmitting ? '保存中...' : '确认调整' }}</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>

    <ConfirmDialog :open="confirmState.open" :title="confirmState.title" :description="confirmState.description" :confirm-text="confirmState.confirmText" :variant="confirmState.variant" :loading="actionSubmitting || formSubmitting" @update:open="confirmState.open = $event" @confirm="runConfirmAction" />
  </section>
</template>

<style scoped>
.product-products-table {
  min-width: 1024px;
}
</style>
