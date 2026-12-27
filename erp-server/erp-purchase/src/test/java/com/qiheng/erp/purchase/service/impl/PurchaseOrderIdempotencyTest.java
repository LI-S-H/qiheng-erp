package com.qiheng.erp.purchase.service.impl;

import com.qiheng.erp.common.exception.BizException;
import com.qiheng.erp.common.operation.BizOperationReceiptStore;
import com.qiheng.erp.common.operation.BusinessOperationTypes;
import com.qiheng.erp.common.operation.entity.BizOperationReceipt;
import com.qiheng.erp.product.domain.entity.Product;
import com.qiheng.erp.product.mapper.ProductMapper;
import com.qiheng.erp.purchase.domain.supplier.entity.Supplier;
import com.qiheng.erp.purchase.mapper.SupplierMapper;
import com.qiheng.erp.warehouse.domain.warehouse.entity.Warehouse;
import com.qiheng.erp.warehouse.mapper.WarehouseMapper;
import com.qiheng.erp.purchase.domain.purchaseorder.dto.PurchaseOrderCreateDto;
import com.qiheng.erp.purchase.domain.purchaseorder.dto.PurchaseOrderItemDto;
import com.qiheng.erp.purchase.mapper.PurchaseOrderMapper;
import com.qiheng.erp.security.context.UserContext;
import com.qiheng.erp.security.domain.dto.LoginUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * 采购单幂等创建：参数指纹归一化与参数冲突拒绝。
 *
 * @author Li
 * @since 2026-12-27
 */
@ExtendWith(MockitoExtension.class)
class PurchaseOrderIdempotencyTest {

    @Mock
    private PurchaseOrderMapper purchaseOrderMapper;
    @Mock
    private BizOperationReceiptStore receiptStore;

    private PurchaseOrderServiceImpl service;
    private MockedStatic<UserContext> userContext;

    @BeforeEach
    void setUp() {
        service = new PurchaseOrderServiceImpl();
        ReflectionTestUtils.setField(service, "purchaseOrderMapper", purchaseOrderMapper);
        ReflectionTestUtils.setField(service, "operationReceiptStore", receiptStore);
        ReflectionTestUtils.setField(service, "transactionManager", mock(PlatformTransactionManager.class));
        LoginUser user = new LoginUser();
        user.setUserId(1L);
        userContext = mockStatic(UserContext.class);
        userContext.when(UserContext::requireCurrentUser).thenReturn(user);
    }

    @AfterEach
    void tearDown() {
        userContext.close();
    }

    @Test
    void requestHashNormalizesNumbersAndBlankFields() {
        PurchaseOrderCreateDto left = createDto("12.50", "200.00", "PO-ITEM-1", 0, null);
        PurchaseOrderCreateDto right = createDto("12.5", "200", "PO-ITEM-2", 2, "");

        String leftHash = ReflectionTestUtils.invokeMethod(service, "requestHash", left);
        String rightHash = ReflectionTestUtils.invokeMethod(service, "requestHash", right);

        assertEquals(leftHash, rightHash);
    }

    @Test
    void requestHashChangesWhenQuantityChanges() {
        String leftHash = ReflectionTestUtils.invokeMethod(service, "requestHash",
                createDto("12.50", "200.00", null, 0, null));
        String rightHash = ReflectionTestUtils.invokeMethod(service, "requestHash",
                createDto("12.50", "100.00", null, 0, null));

        assertNotEquals(leftHash, rightHash);
    }

    @Test
    void serviceValidationRejectsNegativeQuantityAndPrice() {
        PurchaseOrderCreateDto negativeQuantity = createDto("12.50", "-5", null, 0, null);

        BizException quantityError = assertThrows(BizException.class,
                () -> service.createDraft(negativeQuantity));
        assertEquals("采购数量必须大于0", quantityError.getMessage());

        PurchaseOrderCreateDto negativePrice = createDto("-1.00", "5", null, 0, null);
        BizException priceError = assertThrows(BizException.class,
                () -> service.createDraft(negativePrice));
        assertEquals("采购单价不能小于0", priceError.getMessage());
    }

    @Test
    void serviceValidationRejectsOversizedRemarks() {
        PurchaseOrderCreateDto longRemark = createDto("12.50", "5", null, 0, "超".repeat(501));

        BizException error = assertThrows(BizException.class, () -> service.createDraft(longRemark));
        assertEquals("备注最长500个字符", error.getMessage());

        PurchaseOrderCreateDto item = createDto("12.50", "5", null, 0, null);
        item.getItems().getFirst().setRemark("超".repeat(501));
        BizException itemError = assertThrows(BizException.class, () -> service.createDraft(item));
        assertEquals("明细备注最长500个字符", itemError.getMessage());
    }

    @Test
    void createRejectsDisabledMasterDataBeforeGeneratingOrderNumber() {
        SupplierMapper suppliers = mock(SupplierMapper.class);
        WarehouseMapper warehouses = mock(WarehouseMapper.class);
        ProductMapper products = mock(ProductMapper.class);
        ReflectionTestUtils.setField(service, "supplierMapper", suppliers);
        ReflectionTestUtils.setField(service, "warehouseMapper", warehouses);
        ReflectionTestUtils.setField(service, "productMapper", products);
        PurchaseOrderCreateDto dto = createDto("10", "1", null, 0, null);
        Supplier supplier = new Supplier();
        supplier.setStatus(0);
        when(suppliers.selectById(5L)).thenReturn(supplier);
        assertEquals("供应商已停用", assertThrows(BizException.class, () -> service.createDraft(dto)).getMessage());

        supplier.setStatus(1);
        Warehouse warehouse = new Warehouse();
        warehouse.setStatus(0);
        when(warehouses.selectById(6L)).thenReturn(warehouse);
        assertEquals("仓库已停用", assertThrows(BizException.class, () -> service.createDraft(dto)).getMessage());

        warehouse.setStatus(1);
        Product product = new Product();
        product.setId(4L);
        product.setStatus(0);
        when(products.selectByIds(List.of(4L))).thenReturn(List.of(product));
        assertEquals("产品已停用: 4", assertThrows(BizException.class, () -> service.createDraft(dto)).getMessage());
    }

    @Test
    void serviceValidationRejectsUnitPriceWithMoreThanTwoDecimals() {
        PurchaseOrderCreateDto dto = createDto("1.234", "100", null, 0, null);

        BizException error = assertThrows(BizException.class, () -> service.createDraft(dto));

        assertEquals("采购单价最多保留2位小数", error.getMessage());
    }

    @Test
    void publicErpCreateRejectsAiConfirmationNamespaceKey() {
        PurchaseOrderCreateDto dto = createDto("12.50", "200.00", null, 0, null);
        dto.setIdempotencyKey("PURCHASE_ORDER_CREATE:2:call-1");

        BizException error = assertThrows(BizException.class, () -> service.createDraft(dto));

        assertEquals("该幂等标识仅供系统确认操作使用", error.getMessage());
    }

    @Test
    void sameKeyWithDifferentParametersIsRejectedBeforeCreate() {
        PurchaseOrderCreateDto dto = createDto("12.50", "200.00", null, 0, null);
        dto.setIdempotencyKey("PURCHASE_ORDER_CREATE:2:call-1");
        when(receiptStore.find(1L, BusinessOperationTypes.PURCHASE_ORDER_CREATE,
                "PURCHASE_ORDER_CREATE:2:call-1"))
                .thenReturn(new BizOperationReceipt()
                        .setUserId(1L)
                        .setOperationType(BusinessOperationTypes.PURCHASE_ORDER_CREATE)
                        .setOperationKey("PURCHASE_ORDER_CREATE:2:call-1")
                        .setRequestHash("different-hash")
                        .setBusinessId("7001"));

        BizException error = assertThrows(BizException.class, () -> service.createDraftFromConfirmation(dto));

        assertEquals("同一幂等标识已用于不同的采购参数", error.getMessage());
    }

    private PurchaseOrderCreateDto createDto(String unitPrice, String quantity, String itemId,
                                            int precision, String remark) {
        PurchaseOrderItemDto item = new PurchaseOrderItemDto();
        item.setPurchaseOrderItemId(itemId);
        item.setSupplierProductId("51");
        item.setProductId("4");
        item.setQuantityPrecision(precision);
        item.setQuantity(new BigDecimal(quantity));
        item.setUnitPrice(new BigDecimal(unitPrice));
        item.setRemark("明细备注");
        PurchaseOrderCreateDto dto = new PurchaseOrderCreateDto();
        dto.setSupplierId("5");
        dto.setWarehouseId("6");
        dto.setExpectedArrivalDate(LocalDate.now().plusDays(3));
        dto.setRemark(remark);
        dto.setItems(List.of(item));
        return dto;
    }
}
