package com.qiheng.erp.purchase.service.impl;

import lombok.extern.slf4j.Slf4j;
import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.github.yulichang.wrapper.MPJLambdaWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.common.event.dashboard.DashboardTrendInvalidatedEvent;
import com.qiheng.erp.common.event.dashboard.DashboardTrendMetric;
import com.qiheng.erp.common.exception.BizException;
import com.qiheng.erp.common.exception.ErrorCode;
import com.qiheng.erp.common.operation.BizOperationReceiptStore;
import com.qiheng.erp.common.operation.BusinessOperationTypes;
import com.qiheng.erp.common.operation.entity.BizOperationReceipt;
import com.qiheng.erp.common.util.BillNoGenerator;
import com.qiheng.erp.common.util.IdUtil;
import com.qiheng.erp.common.util.QtyUtil;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.LinkedHashMap;
import com.qiheng.erp.common.result.PageResult;
import com.qiheng.erp.product.domain.entity.Product;
import com.qiheng.erp.product.mapper.ProductMapper;
import com.qiheng.erp.purchase.domain.purchaseorder.dto.PurchaseOrderCreateDto;
import com.qiheng.erp.purchase.domain.purchaseorder.dto.PurchaseOrderItemDto;
import com.qiheng.erp.purchase.domain.purchaseorder.dto.PurchaseOrderPageDto;
import com.qiheng.erp.purchase.domain.purchaseorder.dto.PurchaseOrderUpdateDto;
import com.qiheng.erp.purchase.domain.purchaseorder.entity.PurchaseOrder;
import com.qiheng.erp.purchase.domain.purchaseorder.entity.PurchaseOrderItem;
import com.qiheng.erp.purchase.domain.purchaseorder.enums.PurchaseOrderStatus;
import com.qiheng.erp.purchase.domain.purchaseorder.vo.PurchaseOrderDetailVo;
import com.qiheng.erp.purchase.domain.purchaseorder.vo.PurchaseOrderFulfillmentSummaryVo;
import com.qiheng.erp.purchase.domain.purchaseorder.vo.PurchaseOrderItemVo;
import com.qiheng.erp.purchase.domain.purchaseorder.vo.PurchaseOrderTimelineItemVo;
import com.qiheng.erp.purchase.domain.purchaseorder.vo.PurchaseOrderVo;
import com.qiheng.erp.purchase.domain.purchaseorder.vo.PurchaseOrderReturnOverviewVo;
import com.qiheng.erp.purchase.domain.purchaseorder.vo.PurchaseOrderReturnItemOverviewVo;
import com.qiheng.erp.returnorder.domain.port.ReturnType;
import com.qiheng.erp.returnorder.domain.port.ReturnSourceOrderApprovalSummary;
import com.qiheng.erp.returnorder.domain.port.ReturnSourceItemApprovalSummary;
import com.qiheng.erp.returnorder.domain.port.ReturnOrderApprovalSummaryProvider;
import com.qiheng.erp.purchase.domain.supplier.entity.Supplier;
import com.qiheng.erp.purchase.domain.supplierproduct.entity.SupplierProduct;
import com.qiheng.erp.purchase.mapper.PurchaseOrderItemMapper;
import com.qiheng.erp.purchase.mapper.PurchaseOrderMapper;
import com.qiheng.erp.purchase.mapper.SupplierMapper;
import com.qiheng.erp.purchase.mapper.SupplierProductMapper;
import com.qiheng.erp.purchase.service.IPurchaseOrderItemService;
import com.qiheng.erp.purchase.service.IPurchaseOrderService;
import com.qiheng.erp.purchase.domain.supplierscore.enums.TriggerType;
import com.qiheng.erp.purchase.domain.supplierscore.mq.SupplierScoreEventTrigger;
import com.qiheng.erp.purchase.service.support.ScoreRecalcPendingService;
import com.qiheng.erp.purchase.service.support.PurchaseOrderRequestFingerprint;
import com.qiheng.erp.security.context.UserContext;
import com.qiheng.erp.security.domain.dto.LoginUser;
import com.qiheng.erp.warehouse.domain.common.enums.EntryMode;
import com.qiheng.erp.warehouse.domain.common.enums.SourceType;
import com.qiheng.erp.warehouse.domain.inbound.entity.InboundBill;
import com.qiheng.erp.warehouse.domain.inbound.entity.InboundBillItem;
import com.qiheng.erp.warehouse.domain.inbound.enums.InboundType;
import com.qiheng.erp.warehouse.domain.stockbill.enums.StockBillStatus;
import com.qiheng.erp.warehouse.domain.warehouse.entity.Warehouse;
import com.qiheng.erp.warehouse.mapper.InboundBillItemMapper;
import com.qiheng.erp.warehouse.mapper.InboundBillMapper;
import com.qiheng.erp.warehouse.mapper.WarehouseMapper;
import com.qiheng.erp.warehouse.service.support.SourceOperationLockSupport;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.LocalDate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * <p>
 * 采购订单主表 服务实现类
 * </p>
 *
 * @author Li
 * @since 2026-07-31
 */
@Slf4j
@Service
public class PurchaseOrderServiceImpl extends ServiceImpl<PurchaseOrderMapper, PurchaseOrder> implements IPurchaseOrderService {
    @Autowired
    private PurchaseOrderMapper purchaseOrderMapper;
    @Autowired
    private PurchaseOrderItemMapper purchaseOrderItemMapper;
    @Autowired
    private IPurchaseOrderItemService purchaseOrderItemService;
    @Autowired
    private SupplierMapper supplierMapper;
    @Autowired
    private WarehouseMapper warehouseMapper;
    @Autowired
    private ProductMapper productMapper;
    @Autowired
    private SupplierProductMapper supplierProductMapper;
    @Autowired
    private InboundBillMapper inboundBillMapper;
    @Autowired
    private InboundBillItemMapper inboundBillItemMapper;
    @Autowired
    private SourceOperationLockSupport sourceOperationLockSupport;
    @Autowired
    private BillNoGenerator billNoGenerator;
    @Autowired
    private ReturnOrderApprovalSummaryProvider returnOrderApprovalSummaryProvider;
    @Autowired
    private ApplicationEventPublisher applicationEventPublisher;
    @Autowired
    private ObjectProvider<ScoreRecalcPendingService> scorePendingServiceProvider;
    @Autowired
    private BizOperationReceiptStore operationReceiptStore;
    @Autowired
    private PlatformTransactionManager transactionManager;

    /**
     * 采购订单分页查询
     * @param dto 分页查询参数DTO
     * @return 分页查询结果VO
     */
    @Override
    public PageResult<PurchaseOrderVo> page(PurchaseOrderPageDto dto) {
        Long supplierId = IdUtil.parseOptionalLongId(dto.getSupplierId(), "供应商ID");
        Long warehouseId = IdUtil.parseOptionalLongId(dto.getWarehouseId(), "仓库ID");
        String statusName = dto.getStatus() != null ? dto.getStatus().name() : null;
        // 构建查询条件
        LambdaQueryWrapper<PurchaseOrder> wrapper = new LambdaQueryWrapper<PurchaseOrder>()
                .like(StrUtil.isNotBlank(dto.getPurchaseNo()), PurchaseOrder::getPurchaseNo, dto.getPurchaseNo())
                .eq(supplierId != null, PurchaseOrder::getSupplierId, supplierId)
                .eq(warehouseId != null, PurchaseOrder::getWarehouseId, warehouseId)
                .eq(statusName != null, PurchaseOrder::getStatus, statusName)
                .orderByDesc(PurchaseOrder::getCreateTime);
        // 执行分页查询
        Page<PurchaseOrder> page = this.page(dto.toPage(), wrapper);
        List<PurchaseOrderVo> records = page.getRecords().stream().map(this::toVo).toList();
        attachReturnOverviews(records, loadOrderItemsByOrderId(records), false);
        return PageResult.of(
                records,
                (int) page.getTotal(),
                (int) page.getCurrent(),
                (int) page.getSize()
        );
    }

    /**
     * 实体转列表VO
     * @param entity 采购订单实体
     * @return 列表VO
     */
    private PurchaseOrderVo toVo(PurchaseOrder entity) {
        PurchaseOrderVo vo = new PurchaseOrderVo();
        BeanUtil.copyProperties(entity, vo, "id");
        vo.setPurchaseOrderId(entity.getId());
        vo.setTotalAmount(QtyUtil.toDecimal(vo.getTotalAmount()));
        return vo;
    }

    /**
     * 获取采购订单详情（主表 + 明细列表）
     * @param purchaseOrderId 采购订单ID
     * @return 采购订单详情VO
     */
    @Override
    public PurchaseOrderDetailVo getDetail(Long purchaseOrderId) {
        PurchaseOrder order = purchaseOrderMapper.selectById(purchaseOrderId);
        if (order == null) {
            throw new BizException(ErrorCode.DATA_NOT_FOUND);
        }
        // 数量精度必须读取下单时的明细快照，不能随产品档案变更而漂移。
        MPJLambdaWrapper<PurchaseOrderItem> wrapper = new MPJLambdaWrapper<PurchaseOrderItem>()
                .selectAs(PurchaseOrderItem::getId, PurchaseOrderItemVo::getPurchaseOrderItemId)
                .select(PurchaseOrderItem::getPurchaseOrderId)
                .select(PurchaseOrderItem::getPurchaseNo)
                .select(PurchaseOrderItem::getSupplierProductId)
                .select(PurchaseOrderItem::getProductId)
                .select(PurchaseOrderItem::getProductCode)
                .select(PurchaseOrderItem::getProductName)
                .select(PurchaseOrderItem::getUnitName)
                .select(PurchaseOrderItem::getQuantityPrecision)
                .select(PurchaseOrderItem::getQuantity)
                .select(PurchaseOrderItem::getInboundQty)
                .select(PurchaseOrderItem::getUnitPrice)
                .select(PurchaseOrderItem::getTotalAmount)
                .select(PurchaseOrderItem::getSelectedSupplierScore)
                .select(PurchaseOrderItem::getRemark)
                .eq(PurchaseOrderItem::getPurchaseOrderId, purchaseOrderId);
        List<PurchaseOrderItemVo> items = purchaseOrderItemMapper.selectJoinList(PurchaseOrderItemVo.class, wrapper);
        items.forEach(this::convertItemStoredValues);
        // 组装详情VO
        PurchaseOrderDetailVo detail = new PurchaseOrderDetailVo();
        BeanUtil.copyProperties(toVo(order), detail);
        detail.setItems(items);
        detail.setFulfillmentSummary(buildFulfillmentSummary(order, items));
        detail.setTimeline(buildTimeline(order));
        attachReturnOverviews(List.of(detail), loadOrderItemsByOrderId(List.of(detail)), true);
        return detail;
    }

    /** 批量读取当前页订单明细，避免退货概览在列表中产生 N+1 查询。 */
    private Map<Long, List<PurchaseOrderItem>> loadOrderItemsByOrderId(List<PurchaseOrderVo> orders) {
        List<Long> orderIds = orders.stream().map(PurchaseOrderVo::getPurchaseOrderId).toList();
        if (orderIds.isEmpty()) {
            return Map.of();
        }
        return purchaseOrderItemMapper.selectList(new LambdaQueryWrapper<PurchaseOrderItem>()
                        .in(PurchaseOrderItem::getPurchaseOrderId, orderIds))
                .stream().collect(Collectors.groupingBy(PurchaseOrderItem::getPurchaseOrderId));
    }

    /** 在采购模块内以订单总数量、全量入库事实判定退货覆盖度。 */
    private void attachReturnOverviews(List<PurchaseOrderVo> orders,
                                       Map<Long, List<PurchaseOrderItem>> itemsByOrderId,
                                       boolean includeItems) {
        if (orders.isEmpty()) {
            return;
        }
        Map<Long, ReturnSourceOrderApprovalSummary> summaries = returnOrderApprovalSummaryProvider.summarize(
                ReturnType.PURCHASE_RETURN, orders.stream().map(PurchaseOrderVo::getPurchaseOrderId).toList());
        for (PurchaseOrderVo order : orders) {
            ReturnSourceOrderApprovalSummary summary = summaries.get(order.getPurchaseOrderId());
            if (summary == null) {
                continue;
            }
            List<PurchaseOrderItem> sourceItems = itemsByOrderId.getOrDefault(order.getPurchaseOrderId(), List.of());
            boolean hasApprovedReturn = false;
            boolean fullyReturned = !sourceItems.isEmpty();
            List<PurchaseOrderReturnItemOverviewVo> itemOverviews = new ArrayList<>();
            for (PurchaseOrderItem item : sourceItems) {
                ReturnSourceItemApprovalSummary itemSummary = summary.itemSummaries().get(item.getId());
                long approvedQty = itemSummary == null ? 0L : itemSummary.approvedReturnQty();
                long orderedQty = item.getQuantity() == null ? 0L : item.getQuantity();
                long fulfilledQty = item.getInboundQty() == null ? 0L : item.getInboundQty();
                hasApprovedReturn |= approvedQty > 0;
                fullyReturned &= fulfilledQty >= orderedQty && approvedQty >= orderedQty;
                if (includeItems) {
                    PurchaseOrderReturnItemOverviewVo itemOverview = new PurchaseOrderReturnItemOverviewVo();
                    itemOverview.setPurchaseOrderItemId(item.getId());
                    itemOverview.setOrderedQty(QtyUtil.toDecimal(orderedQty));
                    itemOverview.setFulfilledQty(QtyUtil.toDecimal(fulfilledQty));
                    itemOverview.setApprovedReturnQty(QtyUtil.toDecimal(approvedQty));
                    itemOverview.setApprovedReturnAmount(QtyUtil.toDecimal(
                            itemSummary == null ? 0L : itemSummary.approvedReturnAmount()));
                    itemOverviews.add(itemOverview);
                }
            }
            PurchaseOrderReturnOverviewVo overview = new PurchaseOrderReturnOverviewVo();
            overview.setHasReturnOrder(summary.returnOrderCount() > 0);
            overview.setCoverage(!hasApprovedReturn ? "NONE" : fullyReturned ? "FULL" : "PARTIAL");
            overview.setApprovedReturnAmount(QtyUtil.toDecimal(summary.approvedReturnAmount()));
            overview.setReturnOrderCount(summary.returnOrderCount());
            overview.setEffectiveReturnOrderCount(summary.effectiveReturnOrderCount());
            if (includeItems) {
                overview.setItems(itemOverviews);
            }
            order.setReturnOverview(overview);
        }
    }
    /**
     * 新增采购订单草稿。
     *
     * <p>未携带幂等标识时保持原行为；携带时先按“用户 + 操作类型 + 幂等键”查询回执，
     * 首次成功创建在同一事务内写入回执占位并回填真实结果，重复请求直接返回已有采购单。
     * 唯一键冲突在事务外层重新查询已提交回执，避免在同一事务快照内读不到结果。</p>
     *
     * @param dto 新增采购订单请求DTO
     * @return 采购订单详情VO
     */
    @Override
    public PurchaseOrderDetailVo createDraft(PurchaseOrderCreateDto dto) {
        String idempotencyKey = normalizeIdempotencyKey(dto.getIdempotencyKey());
        if (idempotencyKey != null && idempotencyKey.startsWith(
                BusinessOperationTypes.PURCHASE_ORDER_CREATE + ":")) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "该幂等标识仅供系统确认操作使用");
        }
        return createDraftInternal(dto, idempotencyKey);
    }

    /**
     * AI 人工确认内部入口：只接受系统确认命名空间的幂等键。
     *
     * @param dto 采购创建参数
     * @return 采购订单详情VO
     */
    @Override
    public PurchaseOrderDetailVo createDraftFromConfirmation(PurchaseOrderCreateDto dto) {
        String idempotencyKey = normalizeIdempotencyKey(dto.getIdempotencyKey());
        if (idempotencyKey == null || !idempotencyKey.startsWith(
                BusinessOperationTypes.PURCHASE_ORDER_CREATE + ":")) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "采购确认幂等标识不正确");
        }
        return createDraftInternal(dto, idempotencyKey);
    }

    /** 幂等创建公共入口：未带幂等键时保持普通创建行为。 */
    private PurchaseOrderDetailVo createDraftInternal(PurchaseOrderCreateDto dto, String idempotencyKey) {
        if (idempotencyKey == null) {
            return inTransaction(() -> doCreateDraft(dto));
        }
        long userId = UserContext.requireCurrentUser().getUserId();
        String requestHash = requestHash(dto);
        BizOperationReceipt existing = operationReceiptStore.find(
                userId, BusinessOperationTypes.PURCHASE_ORDER_CREATE, idempotencyKey);
        if (existing != null) {
            return reuseReceipt(existing, requestHash);
        }
        try {
            return inTransaction(() -> createWithReceipt(dto, userId, idempotencyKey, requestHash));
        } catch (DuplicateKeyException error) {
            if (!operationReceiptStore.isReceiptConflict(error)) {
                throw error;
            }
            BizOperationReceipt winner = operationReceiptStore.find(
                    userId, BusinessOperationTypes.PURCHASE_ORDER_CREATE, idempotencyKey);
            if (winner == null) {
                throw new BizException(ErrorCode.OPERATION_IN_PROGRESS.getCode(), "采购单正在创建，请稍后重试");
            }
            return reuseReceipt(winner, requestHash);
        }
    }

    /** 事务模板封装，保证业务失败和回执占位一起回滚。 */
    private <T> T inTransaction(java.util.function.Supplier<T> action) {
        return new TransactionTemplate(transactionManager).execute(status -> action.get());
    }

    /** 首次幂等创建：占位回执、创建采购单、回填结果在同一事务内完成。 */
    private PurchaseOrderDetailVo createWithReceipt(PurchaseOrderCreateDto dto, long userId,
                                                    String idempotencyKey, String requestHash) {
        BizOperationReceipt placeholder = new BizOperationReceipt()
                .setUserId(userId)
                .setOperationType(BusinessOperationTypes.PURCHASE_ORDER_CREATE)
                .setOperationKey(idempotencyKey)
                .setRequestHash(requestHash);
        operationReceiptStore.insertPlaceholder(placeholder);
        PurchaseOrderDetailVo detail = doCreateDraft(dto);
        operationReceiptStore.complete(placeholder.getId(),
                String.valueOf(detail.getPurchaseOrderId()), detail.getPurchaseNo(),
                executionResultJson(detail));
        return detail;
    }

    /** 幂等命中：参数一致返回原采购单，参数不一致拒绝，避免混淆两次不同操作。 */
    private PurchaseOrderDetailVo reuseReceipt(BizOperationReceipt receipt, String requestHash) {
        if (!receipt.getRequestHash().equals(requestHash)) {
            throw new BizException(ErrorCode.DATA_DUPLICATE.getCode(), "同一幂等标识已用于不同的采购参数");
        }
        Long orderId = IdUtil.parseRequiredLongId(receipt.getBusinessId(), "采购单ID");
        return getDetail(orderId);
    }

    /** 空字符串视同未携带幂等标识。 */
    private String normalizeIdempotencyKey(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String key = value.trim();
        if (key.length() > 128) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "幂等标识最长128个字符");
        }
        return key;
    }

    /** 业务参数指纹；与 AI 确认模块共用同一归一化实现。 */
    private String requestHash(PurchaseOrderCreateDto dto) {
        return PurchaseOrderRequestFingerprint.sha256(dto);
    }

    /** 保存实际落库结果与业务参数快照，供 AI 恢复与幂等查询使用。 */
    private String executionResultJson(PurchaseOrderDetailVo detail) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("purchaseOrderId", String.valueOf(detail.getPurchaseOrderId()));
        result.put("purchaseNo", detail.getPurchaseNo());
        result.put("orderStatus", detail.getStatus());
        Map<String, Object> finalParams = new LinkedHashMap<>();
        finalParams.put("supplierId", String.valueOf(detail.getSupplierId()));
        finalParams.put("warehouseId", String.valueOf(detail.getWarehouseId()));
        finalParams.put("expectedArrivalDate",
                detail.getExpectedArrivalDate() == null ? null : detail.getExpectedArrivalDate().toString());
        finalParams.put("remark", textOrNull(detail.getRemark()));
        List<Map<String, Object>> items = new ArrayList<>();
        if (detail.getItems() != null) {
            for (PurchaseOrderItemVo item : detail.getItems()) {
                Map<String, Object> line = new LinkedHashMap<>();
                line.put("productId", String.valueOf(item.getProductId()));
                line.put("quantity", item.getQuantity());
                line.put("unitPrice", item.getUnitPrice());
                if (item.isMatchesLatestPrice()) {
                    line.put("matchesLatestPrice", true);
                }
                line.put("remark", textOrNull(item.getRemark()));
                items.add(line);
            }
        }
        finalParams.put("items", items);
        result.put("finalParams", finalParams);
        try {
            return new ObjectMapper().writeValueAsString(result);
        } catch (Exception error) {
            throw new IllegalStateException("采购创建结果序列化失败", error);
        }
    }

    /** 空备注统一为 null，便于 AI 参数比较。 */
    private String textOrNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /**
     * 创建请求业务校验：服务层兜底，确保 AI 内部入口不依赖 Controller 的 Bean Validation。
     *
     * @param dto 采购创建参数
     */
    private void validateCreateRequest(PurchaseOrderCreateDto dto) {
        if (dto == null) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "采购参数不能为空");
        }
        if (StrUtil.isBlank(dto.getSupplierId())) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "供应商ID不能为空");
        }
        if (StrUtil.isBlank(dto.getWarehouseId())) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "入库仓库ID不能为空");
        }
        if (dto.getRemark() != null && dto.getRemark().length() > 500) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "备注最长500个字符");
        }
        if (dto.getItems() == null || dto.getItems().isEmpty()) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "采购明细不能为空");
        }
        for (PurchaseOrderItemDto item : dto.getItems()) {
            if (item == null) {
                throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "采购明细不能为空");
            }
            if (StrUtil.isBlank(item.getSupplierProductId())) {
                throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "供应商供货产品ID不能为空");
            }
            if (StrUtil.isBlank(item.getProductId())) {
                throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "产品ID不能为空");
            }
            if (item.getQuantityPrecision() == null || item.getQuantityPrecision() < 0
                    || item.getQuantityPrecision() > 2) {
                throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "数量精度不合法");
            }
            if (item.getQuantity() == null || item.getQuantity().compareTo(BigDecimal.ZERO) <= 0) {
                throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "采购数量必须大于0");
            }
            if (item.getUnitPrice() == null || item.getUnitPrice().compareTo(BigDecimal.ZERO) < 0) {
                throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "采购单价不能小于0");
            }
            if (item.getUnitPrice().stripTrailingZeros().scale() > 2) {
                throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "采购单价最多保留2位小数");
            }
            if (item.getRemark() != null && item.getRemark().length() > 500) {
                throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "明细备注最长500个字符");
            }
        }
    }

    /**
     * 原采购单草稿创建逻辑；调用方负责事务边界。
     */
    private PurchaseOrderDetailVo doCreateDraft(PurchaseOrderCreateDto dto) {
        validateExpectedArrivalDate(dto.getExpectedArrivalDate());
        validateCreateRequest(dto);
        Long supplierId = IdUtil.parseRequiredLongId(dto.getSupplierId(), "供应商ID");
        Long warehouseId = IdUtil.parseRequiredLongId(dto.getWarehouseId(), "仓库ID");
        // 查询供应商快照
        Supplier supplier = supplierMapper.selectById(supplierId);
        if (supplier == null) {
            throw new BizException(ErrorCode.DATA_NOT_FOUND.getCode(), "供应商不存在");
        }
        if (!Integer.valueOf(1).equals(supplier.getStatus())) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "供应商已停用");
        }
        // 查询仓库快照
        Warehouse warehouse = warehouseMapper.selectById(warehouseId);
        if (warehouse == null) {
            throw new BizException(ErrorCode.DATA_NOT_FOUND.getCode(), "仓库不存在");
        }
        if (!Integer.valueOf(1).equals(warehouse.getStatus())) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "仓库已停用");
        }
        // 批量查询产品快照，避免循环查库
        List<Long> productIds = dto.getItems().stream()
                .map(item -> IdUtil.parseRequiredLongId(item.getProductId(), "产品ID"))
                .toList();
        Map<Long, Product> productMap = productMapper.selectByIds(productIds).stream()
                .collect(Collectors.toMap(Product::getId, p -> p));
        // 批量校验供货关系：必须存在、启用、属于当前供应商且与产品匹配。
        Map<Long, Long> supplierProductToProduct = new LinkedHashMap<>();
        for (PurchaseOrderItemDto itemDto : dto.getItems()) {
            Long supplierProductId = IdUtil.parseRequiredLongId(itemDto.getSupplierProductId(), "供应商供货产品ID");
            Long productId = IdUtil.parseRequiredLongId(itemDto.getProductId(), "产品ID");
            Product product = productMap.get(productId);
            if (product == null) {
                throw new BizException(ErrorCode.DATA_NOT_FOUND.getCode(), "产品不存在: " + productId);
            }
            if (!Integer.valueOf(1).equals(product.getStatus())) {
                throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "产品已停用: " + productId);
            }
            validateQuantityPrecision(itemDto, product.getQuantityPrecision());
            if (supplierProductToProduct.put(supplierProductId, productId) != null) {
                throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "同一供货关系不能重复添加: " + supplierProductId);
            }
        }
        Map<Long, SupplierProduct> relations = validateSupplierProductRelations(supplierId, supplierProductToProduct, true);
        // 获取当前登录用户
        LoginUser loginUser = UserContext.requireCurrentUser();
        // 生成采购单号。Mapper 聚合查询包含逻辑删除记录，避免 Redis 重建后碰撞唯一单号。
        String purchaseNo = billNoGenerator.nextNo("PO", dayPrefix -> purchaseOrderMapper.findMaxPurchaseNoSequence(dayPrefix, BillNoGenerator.SEQUENCE_WIDTH));
        // 构建明细并累加总金额
        BigDecimal totalAmount = BigDecimal.ZERO;
        List<PurchaseOrderItem> items = new ArrayList<>();
        for (PurchaseOrderItemDto itemDto : dto.getItems()) {
            Long productId = IdUtil.parseRequiredLongId(itemDto.getProductId(), "产品ID");
            Product product = productMap.get(productId);
            BigDecimal unitPrice = itemDto.getUnitPrice();
            BigDecimal lineAmount = itemDto.getQuantity().multiply(unitPrice)
                    .setScale(2, RoundingMode.HALF_UP);
            totalAmount = totalAmount.add(lineAmount);
            PurchaseOrderItem item = new PurchaseOrderItem();
            item.setPurchaseOrderId(null);
            item.setPurchaseNo(purchaseNo);
            item.setSupplierProductId(IdUtil.parseRequiredLongId(itemDto.getSupplierProductId(), "供应商供货产品ID"));
            item.setProductId(productId);
            item.setProductCode(product.getProductCode());
            item.setProductName(product.getProductName());
            item.setUnitName(product.getUnitName());
            item.setQuantityPrecision(product.getQuantityPrecision());
            item.setQuantity(QtyUtil.toStored(itemDto.getQuantity()));
            item.setInboundQty(0L);
            item.setUnitPrice(QtyUtil.toStored(unitPrice));
            item.setTotalAmount(QtyUtil.toStored(lineAmount));
            // 评分第2期：审核通过时由后端冻结当时推荐分；草稿、编辑阶段不得信任前端传分。
            item.setSelectedSupplierScore(null);
            item.setRemark(itemDto.getRemark());
            items.add(item);
        }
        // 构建并插入主表
        PurchaseOrder order = new PurchaseOrder();
        order.setPurchaseNo(purchaseNo);
        order.setSupplierId(supplierId);
        order.setSupplierCode(supplier.getSupplierCode());
        order.setSupplierName(supplier.getSupplierName());
        order.setWarehouseId(warehouseId);
        order.setWarehouseName(warehouse.getWarehouseName());
        order.setStatus(PurchaseOrderStatus.DRAFT.name());
        order.setExpectedArrivalDate(dto.getExpectedArrivalDate());
        order.setCreatedById(loginUser.getUserId());
        order.setCreatedByName(loginUser.getRealName());
        order.setTotalAmount(QtyUtil.toStored(totalAmount));
        order.setRemark(dto.getRemark());
        purchaseOrderMapper.insert(order);
        // 回填明细的订单ID并批量插入
        items.forEach(item -> item.setPurchaseOrderId(order.getId()));
        purchaseOrderItemService.saveBatch(items);
        PurchaseOrderDetailVo detail = getDetail(order.getId());
        // 比较创建时已校验的供货价，恢复时不再查询可能已变化的最新价。
        for (PurchaseOrderItemVo line : detail.getItems()) {
            SupplierProduct relation = relations.get(line.getSupplierProductId());
            if (relation != null && relation.getLatestPurchasePrice() != null) {
                line.setMatchesLatestPrice(line.getUnitPrice().compareTo(
                        QtyUtil.toDecimal(relation.getLatestPurchasePrice())) == 0);
            }
        }
        return detail;
    }

    /**
     * 编辑采购订单（全量替换明细，重算总金额）
     * @param purchaseOrderId 采购订单ID
     * @param dto 编辑采购订单请求DTO
     * @return 采购订单详情VO
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public PurchaseOrderDetailVo update(Long purchaseOrderId, PurchaseOrderUpdateDto dto) {
        Long supplierId = IdUtil.parseRequiredLongId(dto.getSupplierId(), "供应商ID");
        Long warehouseId = IdUtil.parseRequiredLongId(dto.getWarehouseId(), "仓库ID");
        validateExpectedArrivalDate(dto.getExpectedArrivalDate());
        // 查询原订单
        PurchaseOrder order = purchaseOrderMapper.selectById(purchaseOrderId);
        if (order == null) {
            throw new BizException(ErrorCode.DATA_NOT_FOUND);
        }
        // 校验状态：仅 DRAFT 和 SUBMITTED（APPROVED 之前）可编辑
        String status = order.getStatus();
        boolean isSubmitted = PurchaseOrderStatus.SUBMITTED.name().equals(status);
        if (!PurchaseOrderStatus.DRAFT.name().equals(status) && !isSubmitted) {
            throw new BizException(ErrorCode.STATUS_INVALID.getCode(), "当前状态不允许编辑");
        }
        // SUBMITTED 状态编辑时预计到货日期必须非空
        if (isSubmitted && dto.getExpectedArrivalDate() == null) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "已提交状态编辑时预计到货日期不能为空");
        }
        // 校验乐观锁版本
        validateVersion(order, dto.getVersion());
        // 校验供应商、仓库
        Supplier supplier = supplierMapper.selectById(supplierId);
        if (supplier == null) {
            throw new BizException(ErrorCode.DATA_NOT_FOUND.getCode(), "供应商不存在");
        }
        Warehouse warehouse = warehouseMapper.selectById(warehouseId);
        if (warehouse == null) {
            throw new BizException(ErrorCode.DATA_NOT_FOUND.getCode(), "仓库不存在");
        }
        // 批量查询产品
        Map<Long, Product> productMap = loadProducts(dto.getItems());
        // 校验供货关系
        Map<Long, Long> supplierProductToProduct = new HashMap<>();
        for (PurchaseOrderItemDto itemDto : dto.getItems()) {
            Long spId = IdUtil.parseRequiredLongId(itemDto.getSupplierProductId(), "供应商供货产品ID");
            Long productId = IdUtil.parseRequiredLongId(itemDto.getProductId(), "产品ID");
            supplierProductToProduct.put(spId, productId);
        }
        validateSupplierProductRelations(supplierId, supplierProductToProduct);
        // 明细全量替换：先全删再全插（参考入库单 replaceItems）
        // 编辑只在 APPROVED 之前进行，此时 inboundQty 必为 0，无需保留
        List<PurchaseOrderItem> existingItems = purchaseOrderItemService.list(
                new LambdaQueryWrapper<PurchaseOrderItem>()
                        .eq(PurchaseOrderItem::getPurchaseOrderId, purchaseOrderId));
        Map<Long, PurchaseOrderItem> existingItemById = existingItems.stream()
                .collect(Collectors.toMap(PurchaseOrderItem::getId, item -> item));
        if (!existingItems.isEmpty()) {
            List<Long> idsToDelete = existingItems.stream()
                    .map(PurchaseOrderItem::getId)
                    .toList();
            purchaseOrderItemService.removeByIds(idsToDelete);
        }
        // 构建新明细并累加总金额
        BigDecimal totalAmount = BigDecimal.ZERO;
        List<PurchaseOrderItem> itemsToSave = new ArrayList<>();
        for (PurchaseOrderItemDto itemDto : dto.getItems()) {
            Long productId = IdUtil.parseRequiredLongId(itemDto.getProductId(), "产品ID");
            Product product = productMap.get(productId);
            if (product == null) {
                throw new BizException(ErrorCode.DATA_NOT_FOUND.getCode(), "产品不存在: " + itemDto.getProductId());
            }
            Integer quantityPrecision = resolveUpdateQuantityPrecision(itemDto, productId, product.getQuantityPrecision(), existingItemById);
            // 单价使用前端提交的业务值
            BigDecimal unitPrice = itemDto.getUnitPrice();
            BigDecimal lineAmount = itemDto.getQuantity().multiply(unitPrice)
                    .setScale(2, RoundingMode.HALF_UP);
            totalAmount = totalAmount.add(lineAmount);
            PurchaseOrderItem item = new PurchaseOrderItem();
            item.setPurchaseOrderId(purchaseOrderId);
            item.setPurchaseNo(order.getPurchaseNo());
            item.setSupplierProductId(IdUtil.parseRequiredLongId(itemDto.getSupplierProductId(), "供应商供货产品ID"));
            item.setProductId(productId);
            item.setProductCode(product.getProductCode());
            item.setProductName(product.getProductName());
            item.setUnitName(product.getUnitName());
            item.setQuantityPrecision(quantityPrecision);
            item.setQuantity(QtyUtil.toStored(itemDto.getQuantity()));
            item.setInboundQty(0L);
            item.setUnitPrice(QtyUtil.toStored(unitPrice));
            item.setTotalAmount(QtyUtil.toStored(lineAmount));
            // 评分第2期：审核通过时由后端冻结当时推荐分；草稿、编辑阶段不得信任前端传分。
            item.setSelectedSupplierScore(null);
            item.setRemark(itemDto.getRemark());
            itemsToSave.add(item);
        }
        if (!itemsToSave.isEmpty()) {
            purchaseOrderItemService.saveBatch(itemsToSave);
        }
        // 更新主表（乐观锁）
        PurchaseOrder update = new PurchaseOrder();
        update.setId(purchaseOrderId);
        update.setSupplierId(supplierId);
        update.setSupplierCode(supplier.getSupplierCode());
        update.setSupplierName(supplier.getSupplierName());
        update.setWarehouseId(warehouseId);
        update.setWarehouseName(warehouse.getWarehouseName());
        update.setExpectedArrivalDate(dto.getExpectedArrivalDate());
        update.setTotalAmount(QtyUtil.toStored(totalAmount));
        update.setRemark(dto.getRemark());
        update.setVersion(dto.getVersion());
        int rows = purchaseOrderMapper.updateById(update);
        if (rows == 0) {
            throw new BizException(ErrorCode.OPERATION_FAILED.getCode(), "数据已发生变化，请刷新后重试");
        }
        return getDetail(purchaseOrderId);
    }

    /**
     * 提交采购订单（DRAFT -> SUBMITTED）
     * @param purchaseOrderId 采购订单ID
     * @param version 乐观锁版本号
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void submit(Long purchaseOrderId, Integer version) {
        PurchaseOrder order = loadAndCheckStatus(purchaseOrderId, version, "仅草稿状态可提交", PurchaseOrderStatus.DRAFT);
        // 校验预计到货日期非空且不早于今天
        if (order.getExpectedArrivalDate() == null) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "预计到货日期不能为空");
        }
        if (order.getExpectedArrivalDate().isBefore(LocalDate.now())) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "预计到货日期不能早于今天");
        }
        // 重新校验供应商、仓库、产品、供货关系
        revalidateOrderBusiness(order);
        LoginUser loginUser = UserContext.requireCurrentUser();
        // 更新状态为已提交
        PurchaseOrder update = new PurchaseOrder();
        update.setId(purchaseOrderId);
        update.setStatus(PurchaseOrderStatus.SUBMITTED.name());
        update.setSubmittedAt(LocalDateTime.now());
        update.setSubmittedById(loginUser.getUserId());
        update.setSubmittedByName(loginUser.getRealName());
        update.setVersion(version);
        int rows = purchaseOrderMapper.updateById(update);
        if (rows == 0) {
            throw new BizException(ErrorCode.OPERATION_FAILED.getCode(), "数据已发生变化，请刷新后重试");
        }
    }

    /**
     * 审核采购订单（SUBMITTED -> APPROVED），并在同一事务内生成 PURCHASE_IN 待确认入库单
     * @param purchaseOrderId 采购订单ID
     * @param version 乐观锁版本号
     */
    @Override
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public void approve(Long purchaseOrderId, Integer version) {
        PurchaseOrder order = loadAndCheckStatus(purchaseOrderId, version, "仅待审核状态可审核", PurchaseOrderStatus.SUBMITTED);
        // 校验预计到货日期非空且不早于今天
        if (order.getExpectedArrivalDate() == null) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "预计到货日期不能为空");
        }
        if (order.getExpectedArrivalDate().isBefore(LocalDate.now())) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "预计到货日期不能早于今天");
        }
        // 重新校验供应商、仓库、产品、供货关系
        revalidateOrderBusiness(order);
        // 获取当前登录用户
        LoginUser loginUser = UserContext.requireCurrentUser();
        // 更新采购订单状态为已审核
        PurchaseOrder update = new PurchaseOrder();
        update.setId(purchaseOrderId);
        update.setStatus(PurchaseOrderStatus.APPROVED.name());
        update.setApprovedById(loginUser.getUserId());
        update.setApprovedByName(loginUser.getRealName());
        update.setApprovedAt(LocalDateTime.now());

        update.setVersion(version);
        int rows = purchaseOrderMapper.updateById(update);
        if (rows == 0) {
            throw new BizException(ErrorCode.OPERATION_FAILED.getCode(), "数据已发生变化，请刷新后重试");
        }
        // 先锁采购单、再锁供应商，与入库回写保持同序；等评分事务提交后读取最新推荐分。
        if (supplierMapper.lockByIdForUpdate(order.getSupplierId()) == null) {
            throw new BizException(ErrorCode.DATA_NOT_FOUND.getCode(), "供应商不存在或已删除");
        }
        List<PurchaseOrderItem> items = purchaseOrderItemService.list(
                new LambdaQueryWrapper<PurchaseOrderItem>()
                        .eq(PurchaseOrderItem::getPurchaseOrderId, purchaseOrderId));
        Map<Long, SupplierProduct> scoreById = supplierProductMapper.selectByIds(items.stream()
                        .map(PurchaseOrderItem::getSupplierProductId).distinct().toList()).stream()
                .collect(Collectors.toMap(SupplierProduct::getId, product -> product));
        for (PurchaseOrderItem item : items) {
            SupplierProduct product = scoreById.get(item.getSupplierProductId());
            if (product == null || !order.getSupplierId().equals(product.getSupplierId())
                    || !item.getProductId().equals(product.getProductId())) {
                throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "供货关系已发生变化，请刷新后重试");
            }
            // 无可用分数保持空值，真实零分不能被当作无评分；审核后不再回写历史快照。
            item.setSelectedSupplierScore("READY".equals(product.getScoreStatus())
                    ? product.getRecommendScore() : null);
        }
        if (!purchaseOrderItemService.updateBatchById(items)) {
            throw new BizException(ErrorCode.OPERATION_FAILED.getCode(), "采购评分快照写入失败，请刷新后重试");
        }
        // 生成 PURCHASE_IN 待确认入库单
        generatePurchaseInboundBill(order);
        // 新审核订单引起的交付窗口变化由每日评分校正处理，不额外触发重算。
        applicationEventPublisher.publishEvent(new DashboardTrendInvalidatedEvent(
                DashboardTrendMetric.PURCHASE, update.getApprovedAt().toLocalDate()));
    }

    /**
     * 接收仓储模块的入库确认事实，回写采购订单累计入库数量和状态。
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void handleInboundConfirmation(InboundBill bill, List<InboundBillItem> inboundItems) {
        // 1. 校验入库单来源类型是否匹配(仅支持采购订单来源)
        if (!SourceType.PURCHASE_ORDER.name().equals(bill.getSourceType()) || bill.getSourceId() == null) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "入库单不是采购订单来源，不能回写采购订单");
        }
        PurchaseOrder order = purchaseOrderMapper.selectById(bill.getSourceId());
        if (order == null) {
            throw new BizException(ErrorCode.DATA_NOT_FOUND.getCode(), "采购订单不存在，无法完成入库确认");
        }
        // 2. 校验采购订单状态是否允许入库确认(仅支持已审核或部分执行状态)
        if (!PurchaseOrderStatus.APPROVED.name().equals(order.getStatus())
                && !PurchaseOrderStatus.PARTIAL_INBOUND.name().equals(order.getStatus())) {
            throw new BizException(ErrorCode.STATUS_INVALID.getCode(), "当前采购订单状态不允许入库确认");
        }
        // 3. 校验入库单明细是否关联采购订单明细且数量是否超过采购订单剩余数量
        List<PurchaseOrderItem> purchaseItems = purchaseOrderItemService.list(
                new LambdaQueryWrapper<PurchaseOrderItem>()
                        .eq(PurchaseOrderItem::getPurchaseOrderId, order.getId()));
        Map<Long, PurchaseOrderItem> itemById = purchaseItems.stream()
                .collect(Collectors.toMap(PurchaseOrderItem::getId, item -> item));
        for (InboundBillItem inboundItem : inboundItems) {
            PurchaseOrderItem purchaseItem = itemById.get(inboundItem.getSourceItemId());
            if (purchaseItem == null) {
                log.error("采购订单[{}]入库回写异常:入库明细[{}]未关联当前采购订单明细(来源明细ID:{},产品编码:{},产品名称:{},入库单号:{})",
                        order.getPurchaseNo(), inboundItem.getId(), inboundItem.getSourceItemId(),
                        inboundItem.getProductCode(), inboundItem.getProductName(), inboundItem.getInboundNo());
                throw new BizException(ErrorCode.PARAM_ERROR.getCode(),
                        "入库明细未关联当前采购订单明细(来源明细ID:" + inboundItem.getSourceItemId()
                                + ",产品编码:" + inboundItem.getProductCode()
                                + ",产品名称:" + inboundItem.getProductName() + ")");
            }
            // 校验入库确认数量是否超过采购订单剩余数量
            long currentQty = inboundItem.getCurrentQty() != null ? inboundItem.getCurrentQty() : 0L;
            long inboundQty = (purchaseItem.getInboundQty() != null ? purchaseItem.getInboundQty() : 0L) + currentQty;
            long planQty = purchaseItem.getQuantity() != null ? purchaseItem.getQuantity() : 0L;
            if (currentQty < 0) {
                log.error("采购订单[{}]入库回写异常:入库明细[{}]本次入库数量为负(来源明细ID:{},产品编码:{},产品名称:{},本次入库:{})",
                        order.getPurchaseNo(), inboundItem.getId(), inboundItem.getSourceItemId(),
                        inboundItem.getProductCode(), inboundItem.getProductName(),
                        QtyUtil.toDecimal(currentQty));
                throw new BizException(ErrorCode.PARAM_ERROR.getCode(),
                        "入库确认数量不能为负(产品编码:" + inboundItem.getProductCode()
                                + ",产品名称:" + inboundItem.getProductName()
                                + ",本次入库:" + QtyUtil.toDecimal(currentQty) + ")");
            }
            if (inboundQty > planQty) {
                log.error("采购订单[{}]入库回写异常:入库明细[{}]入库数量超过剩余数量(来源明细ID:{},产品编码:{},产品名称:{},计划数量:{},已入库:{},本次入库:{})",
                        order.getPurchaseNo(), inboundItem.getId(), inboundItem.getSourceItemId(),
                        inboundItem.getProductCode(), inboundItem.getProductName(),
                        QtyUtil.toDecimal(planQty), QtyUtil.toDecimal(purchaseItem.getInboundQty()),
                        QtyUtil.toDecimal(currentQty));
                throw new BizException(ErrorCode.PARAM_ERROR.getCode(),
                        "入库确认数量超过采购订单剩余数量(产品编码:" + inboundItem.getProductCode()
                                + ",产品名称:" + inboundItem.getProductName()
                                + ",计划数量:" + QtyUtil.toDecimal(planQty)
                                + ",已入库:" + QtyUtil.toDecimal(purchaseItem.getInboundQty())
                                + ",本次入库:" + QtyUtil.toDecimal(currentQty) + ")");
            }
            // 更新采购订单明细累计入库数量
            purchaseItem.setInboundQty(inboundQty);
        }
        if (!purchaseOrderItemService.updateBatchById(purchaseItems)) {
            throw new BizException(ErrorCode.OPERATION_FAILED.getCode(), "采购订单明细回写失败，请刷新后重试");
        }
        // 3. 判断是否全部入库 & 更新订单状态
        boolean allInbound = purchaseItems.stream().allMatch(item ->
                (item.getInboundQty() != null ? item.getInboundQty() : 0L) >= (item.getQuantity() != null ? item.getQuantity() : 0L));
        LocalDateTime completedAt = null;
        if (allInbound) {
            completedAt = bill.getConfirmedAt();
            if (completedAt == null) {
                throw new BizException(ErrorCode.STATUS_INVALID.getCode(), "已确认入库单缺少确认时间，无法完成采购订单");
            }
        }
        order.setStatus(allInbound ? PurchaseOrderStatus.INBOUND_DONE.name() : PurchaseOrderStatus.PARTIAL_INBOUND.name());
        if (allInbound) {
            order.setFullyReceivedAt(completedAt);
        }
        if (purchaseOrderMapper.updateById(order) == 0) {
            throw new BizException(ErrorCode.OPERATION_FAILED.getCode(), "采购订单已发生变化，请刷新后重试");
        }
        // 部分入库及跨午夜迟提交的交付变化允许延迟到每日校正，不注册交付缓存失效回调。
        // 4. 刷新供应商平均到货周期
        if (allInbound) {
            // 平均到货周期会先写 SP、后写 supplier；先锁 supplier 才能与评分校正保持统一行锁顺序。
            if (supplierMapper.lockByIdForUpdate(order.getSupplierId()) == null) {
                throw new BizException(ErrorCode.DATA_NOT_FOUND.getCode(), "供应商不存在，无法完成入库回写");
            }
            refreshAverageDeliveryDays(order.getSupplierId());
            // 当前事务还会继续累加 score_basis_amount；提交后才投递，确保消费者看到完整事实。
            // 5. 发送完全入库评分消息
            registerScoreRecalculationAfterCommit(order.getSupplierId(), order.getId(), order.getPurchaseNo());
        }
        if (!allInbound) {
            generatePurchaseInboundBill(order);
        }
    }

    /** 首次完全入库才登记评分事件，部分入库交由每日校正处理。 */
    private void registerScoreRecalculationAfterCommit(Long supplierId, Long purchaseOrderId, String purchaseNo) {
        SupplierScoreEventTrigger trigger = new SupplierScoreEventTrigger();
        trigger.setSupplierId(supplierId);
        trigger.setTriggerType(TriggerType.INBOUND_TRIGGER);
        trigger.setSourceRefId(purchaseOrderId);
        trigger.setSourceRefNo(purchaseNo);
        trigger.setOccurredAt(System.currentTimeMillis());
        Runnable publish = () -> {
            ScoreRecalcPendingService pendingService = scorePendingServiceProvider.getIfAvailable();
            if (pendingService == null) {
                log.error("完全入库评分事件未投递：MQ 服务不可用 supplierId={} purchaseNo={}，等待每日校正",
                        supplierId, purchaseNo);
                return;
            }
            try {
                pendingService.mergeAndScheduleFire(trigger);
            } catch (RuntimeException e) {
                // 事务已提交，异常无法回滚入库；保留日志并由每日校正补齐评分。
                log.error("完全入库评分事件投递失败 supplierId={} purchaseNo={}，等待每日校正",
                        supplierId, purchaseNo, e);
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    publish.run();
                }
            });
        } else {
            publish.run();
        }
    }

    /**
     * 仅使用最近 180 天已完全入库的采购事实，按采购明细金额加权计算到货周期。
     * 部分入库不具备完整履约终点，不进入任何平均周期样本。
     */
    private void refreshAverageDeliveryDays(Long supplierId) {
        LocalDateTime sampleStart = LocalDate.now().minusDays(180).atStartOfDay();
        // 1. 查询最近 180 天已完全入库的采购订单
        List<PurchaseOrder> completedOrders = purchaseOrderMapper.selectList(
                new LambdaQueryWrapper<PurchaseOrder>()
                        .eq(PurchaseOrder::getSupplierId, supplierId)
                        .eq(PurchaseOrder::getStatus, PurchaseOrderStatus.INBOUND_DONE.name())
                        .ge(PurchaseOrder::getFullyReceivedAt, sampleStart)
                        .isNotNull(PurchaseOrder::getApprovedAt)
                        .isNotNull(PurchaseOrder::getFullyReceivedAt));
        if (completedOrders.isEmpty()) {
            return;
        }
        // 2. 查询采购订单明细
        Map<Long, PurchaseOrder> orderById = completedOrders.stream()
                .collect(Collectors.toMap(PurchaseOrder::getId, item -> item));
        List<PurchaseOrderItem> items = purchaseOrderItemMapper.selectList(
                new LambdaQueryWrapper<PurchaseOrderItem>()
                        .in(PurchaseOrderItem::getPurchaseOrderId, orderById.keySet()));
        // 3. 计算到货周期
        Map<Long, DeliveryPeriodAggregate> aggregates = new HashMap<>();
        for (PurchaseOrderItem item : items) {
            // 3.1 跳过无效明细
            if (item.getSupplierProductId() == null || item.getTotalAmount() == null || item.getTotalAmount() <= 0) {
                continue;
            }
            PurchaseOrder completedOrder = orderById.get(item.getPurchaseOrderId());
            // 3.2 获取到货周期秒数
            long seconds = Math.max(0, Duration.between(
                    completedOrder.getApprovedAt(), completedOrder.getFullyReceivedAt()).getSeconds());
            // 3.3 计算到货周期天数
            BigDecimal days = BigDecimal.valueOf(seconds)
                    .divide(BigDecimal.valueOf(86_400), 8, RoundingMode.HALF_UP);
            // 3.4 按产品累加累加到货周期
            aggregates.computeIfAbsent(item.getSupplierProductId(), ignored -> new DeliveryPeriodAggregate())
                    .add(days, item.getTotalAmount());
        }
        // 4. 更新供应商产品到货周期
        DeliveryPeriodAggregate supplierAggregate = new DeliveryPeriodAggregate();
        for (Map.Entry<Long, DeliveryPeriodAggregate> entry : aggregates.entrySet()) {
            DeliveryPeriodAggregate aggregate = entry.getValue();
            supplierAggregate.add(aggregate);
            SupplierProduct update = new SupplierProduct()
                    .setId(entry.getKey())
                    .setAvgDeliveryDays(aggregate.averageDays());
            supplierProductMapper.updateById(update);
        }
        // 5. 更新供应商到货周期
        if (supplierAggregate.hasSample()) {
            Supplier supplier = new Supplier()
                    .setId(supplierId)
                    .setAvgDeliveryDays(supplierAggregate.averageDays());
            supplierMapper.updateById(supplier);
        }
    }

    /**
     * 供应商产品到货周期加权累加器
     */
    private static final class DeliveryPeriodAggregate {
        private BigDecimal weightedDays = BigDecimal.ZERO;
        private BigDecimal totalAmount = BigDecimal.ZERO;

        private void add(BigDecimal days, long amount) {
            BigDecimal weight = BigDecimal.valueOf(amount);
            weightedDays = weightedDays.add(days.multiply(weight));
            totalAmount = totalAmount.add(weight);
        }

        private void add(DeliveryPeriodAggregate other) {
            weightedDays = weightedDays.add(other.weightedDays);
            totalAmount = totalAmount.add(other.totalAmount);
        }

        private boolean hasSample() {
            return totalAmount.signum() > 0;
        }

        private BigDecimal averageDays() {
            return weightedDays.divide(totalAmount, 2, RoundingMode.HALF_UP);
        }
    }

    /**
     * 取消采购订单。已审核订单仅在尚未发生任何确认入库事实时允许取消。
     * @param purchaseOrderId 采购订单ID
     * @param version 乐观锁版本号
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void cancel(Long purchaseOrderId, Integer version) {
        // 1. 加载采购订单
        PurchaseOrder existing = purchaseOrderMapper.selectById(purchaseOrderId);
        if (existing == null) {
            throw new BizException(ErrorCode.DATA_NOT_FOUND.getCode(), "采购订单不存在");
        }
        // 2. 校验采购订单状态是否可取消
        if (PurchaseOrderStatus.APPROVED.name().equals(existing.getStatus())) {
            sourceOperationLockSupport.acquire(SourceType.PURCHASE_ORDER.name(), existing.getId());
            existing = purchaseOrderMapper.selectById(purchaseOrderId);
            if (existing == null) {
                throw new BizException(ErrorCode.DATA_NOT_FOUND.getCode(), "采购订单已被其他人修改，请刷新后重试");
            }
        }
        // 3. 重复取消不重复变更采购订单状态
        if (PurchaseOrderStatus.CANCELLED.name().equals(existing.getStatus())) {
            return;
        }
        // 4. 校验采购订单状态是否可取消
        PurchaseOrder order = loadAndCheckStatus(purchaseOrderId, version,
                "仅草稿、待审核和未入库的已审核状态可取消",
                PurchaseOrderStatus.DRAFT, PurchaseOrderStatus.SUBMITTED, PurchaseOrderStatus.APPROVED);
        if (PurchaseOrderStatus.APPROVED.name().equals(order.getStatus())) {
            // 5. 已审核采购单取消时，必须先确认没有任何入库事实，再作废全部未确认入库工作单
            cancelPendingInboundBills(order);
        }
        // 更新状态为已取消
        PurchaseOrder update = new PurchaseOrder();
        update.setId(purchaseOrderId);
        update.setStatus(PurchaseOrderStatus.CANCELLED.name());
        update.setVersion(version);
        int rows = purchaseOrderMapper.updateById(update);
        if (rows == 0) {
            throw new BizException(ErrorCode.OPERATION_FAILED.getCode(), "数据已发生变化，请刷新后重试");
        }
        // 取消订单引起的交付窗口变化由每日评分校正处理。
        if (PurchaseOrderStatus.APPROVED.name().equals(order.getStatus()) && order.getApprovedAt() != null) {
            applicationEventPublisher.publishEvent(new DashboardTrendInvalidatedEvent(
                    DashboardTrendMetric.PURCHASE, order.getApprovedAt().toLocalDate()));
        }
    }

    /**
     * 已审核采购单取消时，必须先确认没有任何入库事实，再作废全部未确认入库工作单。
     * 工作单使用自身乐观锁更新，和仓库确认并发时任一方失败后由外层事务统一回滚。
     */
    private void cancelPendingInboundBills(PurchaseOrder order) {
        // 校验采购订单是否有已确认入库事实
        List<InboundBill> allBills = inboundBillMapper.selectList(new LambdaQueryWrapper<InboundBill>()
                .eq(InboundBill::getSourceType, SourceType.PURCHASE_ORDER.name())
                .eq(InboundBill::getSourceId, order.getId()));
        boolean hasConfirmed = allBills.stream()
                .anyMatch(bill -> StockBillStatus.CONFIRMED.name().equals(bill.getStatus()));
        if (hasConfirmed) {
            throw new BizException(ErrorCode.STATUS_INVALID.getCode(), "已发生入库事实的采购订单不允许取消");
        }
        // 作废全部未确认入库工作单
        for (InboundBill bill : allBills) {
            if (!StockBillStatus.DRAFT.name().equals(bill.getStatus())
                    && !StockBillStatus.PENDING_CONFIRM.name().equals(bill.getStatus())) {
                continue;
            }
            InboundBill update = new InboundBill();
            update.setId(bill.getId());
            update.setStatus(StockBillStatus.CANCELLED.name());
            update.setVersion(bill.getVersion());
            if (inboundBillMapper.updateById(update) == 0) {
                throw new BizException(ErrorCode.OPERATION_FAILED.getCode(),
                        "入库单[" + bill.getInboundNo() + "]状态已变更，无法取消采购订单");
            }
        }
    }

    /**
     * 草稿允许预计到货为空，但填写后不得早于当前业务日。
     *
     * @param expectedArrivalDate 预计到货日期
     */
    private void validateExpectedArrivalDate(LocalDate expectedArrivalDate) {
        if (expectedArrivalDate != null && expectedArrivalDate.isBefore(LocalDate.now())) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "预计到货日期不能早于今天");
        }
    }

    /**
     * 加载采购订单并校验状态与乐观锁版本
     */
    private PurchaseOrder loadAndCheckStatus(Long purchaseOrderId, Integer version,
                                             String statusMessage, PurchaseOrderStatus... allowedStatuses) {
        PurchaseOrder order = purchaseOrderMapper.selectById(purchaseOrderId);
        if (order == null) {
            throw new BizException(ErrorCode.DATA_NOT_FOUND);
        }
        // 校验状态是否在允许范围内
        boolean statusAllowed = false;
        for (PurchaseOrderStatus allowed : allowedStatuses) {
            if (allowed.name().equals(order.getStatus())) {
                statusAllowed = true;
                break;
            }
        }
        if (!statusAllowed) {
            throw new BizException(ErrorCode.STATUS_INVALID.getCode(), statusMessage);
        }
        validateVersion(order, version);
        return order;
    }

    /**
     * 校验乐观锁版本号是否匹配
     * @param order 采购订单实体
     * @param expectedVersion 期望的版本号
     */
    private void validateVersion(PurchaseOrder order, Integer expectedVersion) {
        if (order.getVersion() == null || !order.getVersion().equals(expectedVersion)) {
            throw new BizException(ErrorCode.OPERATION_FAILED.getCode(), "数据已发生变化，请刷新后重试");
        }
    }

    /**
     * 批量查询产品并返回产品ID到产品实体的映射
     * @param items 采购明细DTO列表
     * @return 产品ID到产品实体的映射
     */
    private Map<Long, Product> loadProducts(List<PurchaseOrderItemDto> items) {
        List<Long> productIds = items.stream()
                .map(item -> IdUtil.parseRequiredLongId(item.getProductId(), "产品ID"))
                .toList();
        return productMapper.selectByIds(productIds).stream()
                .collect(Collectors.toMap(Product::getId, p -> p));
    }

    /**
     * 校验供货关系：供货关系存在、属于当前供应商且与产品匹配
     * @param supplierId 供应商ID
     * @param supplierProductToProduct 供货关系ID到产品ID的映射
     */
    private void validateSupplierProductRelations(Long supplierId, Map<Long, Long> supplierProductToProduct) {
        validateSupplierProductRelations(supplierId, supplierProductToProduct, false);
    }

    /**
     * 校验供货关系：存在、属于当前供应商且与产品匹配；创建时额外要求处于启用状态。
     *
     * @param requireEnabled 是否要求供货关系当前处于启用状态
     * @return 按供货关系 ID 索引的已校验记录
     */
    private Map<Long, SupplierProduct> validateSupplierProductRelations(Long supplierId,
            Map<Long, Long> supplierProductToProduct, boolean requireEnabled) {
        // 校验供货关系存在
        List<SupplierProduct> supplierProducts = supplierProductMapper.selectByIds(supplierProductToProduct.keySet());
        Map<Long, SupplierProduct> spMap = supplierProducts.stream()
                .collect(Collectors.toMap(SupplierProduct::getId, sp -> sp));
        for (Map.Entry<Long, Long> entry : supplierProductToProduct.entrySet()) {
            Long spId = entry.getKey();
            Long productId = entry.getValue();
            SupplierProduct sp = spMap.get(spId);
            if (sp == null) {
                throw new BizException(ErrorCode.DATA_NOT_FOUND.getCode(), "供货关系不存在: " + spId);
            }
            if (!sp.getSupplierId().equals(supplierId)) {
                throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "供货关系不属于当前供应商: " + spId);
            }
            if (!sp.getProductId().equals(productId)) {
                throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "供货关系与产品不匹配: " + spId);
            }
            if (requireEnabled && (sp.getStatus() == null || sp.getStatus() != 1)) {
                throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "供货关系已停用: " + spId);
            }
        }
        return spMap;
    }

    /**
     * 重新校验采购订单的业务数据：供应商、仓库、明细、供货关系
     * @param order 采购订单实体
     */
    private void revalidateOrderBusiness(PurchaseOrder order) {
        // 校验供应商存在
        if (supplierMapper.selectById(order.getSupplierId()) == null) {
            throw new BizException(ErrorCode.DATA_NOT_FOUND.getCode(), "供应商不存在");
        }
        // 校验仓库存在
        if (warehouseMapper.selectById(order.getWarehouseId()) == null) {
            throw new BizException(ErrorCode.DATA_NOT_FOUND.getCode(), "仓库不存在");
        }
        // 查询明细
        List<PurchaseOrderItem> items = purchaseOrderItemService.list(
                new LambdaQueryWrapper<PurchaseOrderItem>()
                        .eq(PurchaseOrderItem::getPurchaseOrderId, order.getId()));
        if (items.isEmpty()) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "采购明细不能为空");
        }
        for (PurchaseOrderItem item : items) {
            if (item.getQuantityPrecision() == null || item.getQuantityPrecision() < 0 || item.getQuantityPrecision() > 2) {
                throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "采购明细数量精度快照无效: " + item.getId());
            }
            BigDecimal quantity = QtyUtil.toDecimal(item.getQuantity());
            if (quantity == null || quantity.signum() <= 0 || quantity.stripTrailingZeros().scale() > item.getQuantityPrecision()) {
                throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "采购明细数量不符合精度快照: " + item.getId());
            }
        }
        // 校验供货关系仍然有效
        Map<Long, Long> supplierProductToProduct = items
                .stream()
                .collect(Collectors.toMap(PurchaseOrderItem::getSupplierProductId, PurchaseOrderItem::getProductId));
        if(supplierProductToProduct.size() != items.size()) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "采购明细有误,有产品无与之匹配的供应商");
        }
        validateSupplierProductRelations(order.getSupplierId(), supplierProductToProduct);
    }

    /**
     * 客户端需要回传精度以保证表单契约完整，但精度只能由服务端产品主数据裁决。
     */
    private void validateQuantityPrecision(PurchaseOrderItemDto itemDto, Integer serverPrecision) {
        int precision = serverPrecision == null ? 0 : serverPrecision;
        if (!Integer.valueOf(precision).equals(itemDto.getQuantityPrecision())) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "数量精度与当前产品不一致，请刷新产品后重试");
        }
        BigDecimal quantity = itemDto.getQuantity();
        if (quantity.stripTrailingZeros().scale() > precision) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "采购数量最多保留 " + precision + " 位小数");
        }
    }

    /**
     * 编辑时，已有明细必须使用下单时的精度快照；仅新增明细才读取当前产品精度。
     */
    private Integer resolveUpdateQuantityPrecision(PurchaseOrderItemDto itemDto, Long productId, Integer productPrecision,
                                                    Map<Long, PurchaseOrderItem> existingItemById) {
        if (StrUtil.isBlank(itemDto.getPurchaseOrderItemId())) {
            validateQuantityPrecision(itemDto, productPrecision);
            return productPrecision == null ? 0 : productPrecision;
        }
        Long itemId = IdUtil.parseRequiredLongId(itemDto.getPurchaseOrderItemId(), "采购订单明细ID");
        PurchaseOrderItem existingItem = existingItemById.get(itemId);
        if (existingItem == null) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "采购订单明细不属于当前订单: " + itemDto.getPurchaseOrderItemId());
        }
        if (!productId.equals(existingItem.getProductId())) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "变更采购明细产品时必须作为新增明细提交");
        }
        int snapshotPrecision = existingItem.getQuantityPrecision() == null ? 0 : existingItem.getQuantityPrecision();
        if (!Integer.valueOf(snapshotPrecision).equals(itemDto.getQuantityPrecision())) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "数量精度与原采购明细快照不一致，请刷新后重试");
        }
        if (itemDto.getQuantity().stripTrailingZeros().scale() > snapshotPrecision) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "采购数量最多保留 " + snapshotPrecision + " 位小数");
        }
        return snapshotPrecision;
    }

    /**
     * 审核通过后生成 PURCHASE_IN 待确认入库单
     * @param order 采购订单实体
     */
    private void generatePurchaseInboundBill(PurchaseOrder order) {
        Long activeCount = inboundBillMapper.selectCount(new LambdaQueryWrapper<InboundBill>()
                .eq(InboundBill::getSourceType, SourceType.PURCHASE_ORDER.name())
                .eq(InboundBill::getSourceId, order.getId())
                .in(InboundBill::getStatus, StockBillStatus.DRAFT.name(), StockBillStatus.PENDING_CONFIRM.name()));
        if (activeCount != null && activeCount > 0) {
            log.warn("采购订单[{}]已存在未确认入库单，跳过生成", order.getPurchaseNo());
            return;
        }
        // 查询采购明细
        List<PurchaseOrderItem> items = purchaseOrderItemService.list(
                new LambdaQueryWrapper<PurchaseOrderItem>()
                        .eq(PurchaseOrderItem::getPurchaseOrderId, order.getId()));
        if (items.isEmpty()) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "采购明细为空，无法生成入库单");
        }
        // 已全部入库时不创建空的待确认入库单；正常分支至少保留一条剩余明细。
        boolean hasRemainingQuantity = items.stream().anyMatch(item -> {
            long planQty = item.getQuantity() != null ? item.getQuantity() : 0L;
            long inboundQty = item.getInboundQty() != null ? item.getInboundQty() : 0L;
            return planQty > inboundQty;
        });
        if (!hasRemainingQuantity) {
            return;
        }
        // 生成入库单号
        String inboundNo = billNoGenerator.nextNo(InboundType.PURCHASE_IN.billNoPrefix(),
                dayPrefix -> inboundBillMapper.findMaxInboundNoSequence(dayPrefix, BillNoGenerator.SEQUENCE_WIDTH));
        // 获取当前登录用户（审核人即入库单负责人）
        LoginUser loginUser = UserContext.requireCurrentUser();
        Long currentUserId = loginUser.getUserId();
        String currentUserName = loginUser.getRealName();
        // 构建入库单主表
        InboundBill bill = new InboundBill()
                .setInboundNo(inboundNo)
                .setInboundType(InboundType.PURCHASE_IN.name())
                .setSourceType(SourceType.PURCHASE_ORDER.name())
                .setSourceId(order.getId())
                .setSourceNo(order.getPurchaseNo())
                .setSourcePartyId(order.getSupplierId())
                .setSourcePartyName(order.getSupplierName())
                .setEntryMode(EntryMode.SOURCE_GENERATED.name())
                .setWarehouseId(order.getWarehouseId())
                .setWarehouseName(order.getWarehouseName())
                .setStatus(StockBillStatus.PENDING_CONFIRM.name())
                .setExpectedArrivalDate(order.getExpectedArrivalDate())
                .setCreatedById(currentUserId)
                .setCreatedByName(currentUserName)
                .setResponsibleById(currentUserId)
                .setResponsibleByName(currentUserName)
                .setRemark(order.getRemark());
        inboundBillMapper.insert(bill);
        // 构建入库单明细
        List<InboundBillItem> billItems = new ArrayList<>();
        for (PurchaseOrderItem item : items) {
            Integer precision = item.getQuantityPrecision() != null ? item.getQuantityPrecision() : 0;
            Long planQty = item.getQuantity() != null ? item.getQuantity() : 0L;
            Long processedQty = item.getInboundQty() != null ? item.getInboundQty() : 0L;
            long pendingQty = Math.max(0L, planQty - processedQty);
            if (pendingQty == 0L) {
                continue;
            }
            InboundBillItem billItem = new InboundBillItem()
                    .setInboundBillId(bill.getId())
                    .setInboundNo(inboundNo)
                    .setSourceItemId(item.getId())
                    .setProductId(item.getProductId())
                    .setProductCode(item.getProductCode())
                    .setProductName(item.getProductName())
                    .setUnitName(item.getUnitName())
                    .setQuantityPrecision(precision)
                    .setPlanQty(planQty)
                    .setProcessedQty(processedQty)
                    .setCurrentQty(0L)
                    .setPendingQty(pendingQty)
                    .setQualifiedQty(0L)
                    .setDefectiveQty(0L)
                    .setUnitPrice(item.getUnitPrice() == null ? 0L : item.getUnitPrice());
            billItems.add(billItem);
        }
        // 等效于 IService#saveBatch：单条循环入库（MyBatis-Plus saveBatch 默认实现也是循环 insert）
        for (InboundBillItem billItem : billItems) {
            inboundBillItemMapper.insert(billItem);
        }
    }

    /**
     * 构建采购订单完成摘要
     */
    private PurchaseOrderFulfillmentSummaryVo buildFulfillmentSummary(PurchaseOrder order,
                                                                        List<PurchaseOrderItemVo> items) {
        BigDecimal totalAmount = QtyUtil.defaultZero(QtyUtil.toDecimal(order.getTotalAmount()));
        BigDecimal inboundAmount = items.stream()
                .map(item -> {
                    BigDecimal inboundQty = item.getInboundQty() == null ? BigDecimal.ZERO : item.getInboundQty();
                    BigDecimal quantity = item.getQuantity() == null ? BigDecimal.ZERO : item.getQuantity();
                BigDecimal unitPrice = QtyUtil.defaultZero(QtyUtil.toDecimal(item.getUnitPrice()));
                    return inboundQty.min(quantity).multiply(unitPrice);
                })
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .setScale(2, RoundingMode.HALF_UP);
        BigDecimal completionRate = totalAmount.signum() == 0 ? BigDecimal.ZERO
                : inboundAmount.multiply(BigDecimal.valueOf(100)).divide(totalAmount, 2, RoundingMode.HALF_UP);
        return new PurchaseOrderFulfillmentSummaryVo()
                .setCalculationMode("AMOUNT_WEIGHTED")
                .setTotalAmount(totalAmount)
                .setInboundAmount(inboundAmount)
                .setCompletionRate(completionRate);
    }
    /**
     * 构建采购订单时间线
     */
    private List<PurchaseOrderTimelineItemVo> buildTimeline(PurchaseOrder order) {
        List<PurchaseOrderTimelineItemVo> timeline = new ArrayList<>();
        addTimelineItem(timeline, "CREATED", order.getCreatedByName(), order.getCreateTime(), null, null);
        addTimelineItem(timeline, "SUBMITTED", order.getSubmittedByName(), order.getSubmittedAt(), null, null);
        addTimelineItem(timeline, "APPROVED", order.getApprovedByName(), order.getApprovedAt(), null, null);
        List<InboundBill> inboundBills = inboundBillMapper.selectList(new LambdaQueryWrapper<InboundBill>()
                .eq(InboundBill::getSourceType, SourceType.PURCHASE_ORDER.name())
                .eq(InboundBill::getSourceId, order.getId())
                .orderByAsc(InboundBill::getCreateTime));
        for (InboundBill bill : inboundBills) {
            addTimelineItem(timeline, "INBOUND_CREATED", "系统", bill.getCreateTime(), bill.getId(), bill.getInboundNo());
            if (StockBillStatus.CONFIRMED.name().equals(bill.getStatus())) {
                addTimelineItem(timeline, "INBOUND_CONFIRMED", bill.getConfirmedByName(), bill.getConfirmedAt(),
                        bill.getId(), bill.getInboundNo());
            }
        }
        timeline.sort(Comparator.comparing(PurchaseOrderTimelineItemVo::getOccurredAt,
                Comparator.nullsLast(Comparator.naturalOrder())));
        return timeline;
    }

    /**
     * 添加采购订单时间线事件
     */
    private void addTimelineItem(List<PurchaseOrderTimelineItemVo> timeline, String event, String operatorName,
                                 LocalDateTime occurredAt, Long inboundBillId, String inboundBillNo) {
        if (occurredAt == null) {
            return;
        }
        timeline.add(new PurchaseOrderTimelineItemVo()
                .setEvent(event)
                .setOperatorName(StrUtil.blankToDefault(operatorName, "系统"))
                .setOccurredAt(occurredAt)
                .setInboundBillId(inboundBillId)
                .setInboundBillNo(inboundBillNo));
    }

    /**
     * 明细中100倍存储字段转业务值
     */
    private void convertItemStoredValues(PurchaseOrderItemVo vo) {
        vo.setQuantity(QtyUtil.toDecimal(vo.getQuantity()));
        vo.setInboundQty(QtyUtil.toDecimal(vo.getInboundQty()));
        vo.setUnitPrice(QtyUtil.toDecimal(vo.getUnitPrice()));
        vo.setTotalAmount(QtyUtil.toDecimal(vo.getTotalAmount()));
        vo.setSelectedSupplierScore(QtyUtil.toDecimal(vo.getSelectedSupplierScore()));
    }

}
