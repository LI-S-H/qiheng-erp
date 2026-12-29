package com.qiheng.erp.ai.agent.knowledge.guard;

import com.qiheng.erp.returnorder.domain.vo.ReturnOrderDetailVo;
import com.qiheng.erp.returnorder.service.IReturnOrderService;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ProcessOperationRegistryTest {

    @Test
    void mapsAllWriteToolsAndResolvesReturnDirectionFromTrustedSource() {
        IReturnOrderService returnOrders = mock(IReturnOrderService.class);
        var detail = new ReturnOrderDetailVo();
        detail.setReturnType("SALES_RETURN");
        when(returnOrders.getDetail(88L)).thenReturn(detail);
        var registry = new ProcessOperationRegistry(returnOrders);

        assertThat(registry.resolve("prepare_purchase_order_draft", Map.of()).orElseThrow())
                .extracting(ProcessOperationRegistry.Binding::processCode, ProcessOperationRegistry.Binding::operationCode)
                .containsExactly("PURCHASE_ORDER", "CREATE");
        assertThat(registry.resolve("cancel_sales_order", Map.of()).orElseThrow())
                .extracting(ProcessOperationRegistry.Binding::processCode, ProcessOperationRegistry.Binding::operationCode)
                .containsExactly("SALES_ORDER", "CANCEL");
        // 修改已有退货单时以数据库既有方向为准，忽略模型传入的相反方向
        assertThat(registry.resolve("update_return_order_draft", Map.of("request",
                Map.of("returnType", "PURCHASE_RETURN", "returnOrderId", "88"))).orElseThrow())
                .extracting(ProcessOperationRegistry.Binding::processCode, ProcessOperationRegistry.Binding::operationCode)
                .containsExactly("SALES_RETURN", "UPDATE");
        assertThat(registry.resolve("update_return_order_draft", Map.of("returnType", "PURCHASE_RETURN"))).isEmpty();
        assertThat(registry.resolve("prepare_return_order_draft", Map.of("returnType", "SALES_RETURN")).orElseThrow()
                .processCode()).isEqualTo("SALES_RETURN");
        // 提交/取消退货单不信任参数里的 returnType，必须查询已存在退货单方向
        assertThat(registry.resolve("submit_return_order", Map.of("returnOrderId", "88",
                "returnType", "PURCHASE_RETURN")).orElseThrow())
                .extracting(ProcessOperationRegistry.Binding::processCode, ProcessOperationRegistry.Binding::operationCode)
                .containsExactly("SALES_RETURN", "SUBMIT");
        assertThat(registry.resolve("cancel_return_order", Map.of("returnOrderId", "999", "returnType", "SALES_RETURN")))
                .isEmpty();
        assertThat(registry.resolve("prepare_return_order_draft", Map.of("returnType", "OTHER"))).isEmpty();
        assertThat(registry.resolve("search_process_knowledge", Map.of())).isEmpty();
        // 模型伪造的流程编码/知识 ID 不影响绑定结果
        assertThat(registry.resolve("prepare_sales_order_draft", Map.of("processCode", "PURCHASE_ORDER",
                "knowledgeId", 1)).orElseThrow().processCode()).isEqualTo("SALES_ORDER");
    }
}
