package com.qiheng.erp.ai.agent.knowledge.guard;

import com.qiheng.erp.ai.shared.constant.OrderToolNames;
import com.qiheng.erp.returnorder.domain.vo.ReturnOrderDetailVo;
import com.qiheng.erp.returnorder.service.IReturnOrderService;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 业务写工具到流程/操作的确定性绑定。
 *
 * <p>只按现有工具名称与可信业务参数/已存在退货单确定流程编码，不读取模型提供的流程编码、
 * 知识 ID 或评分；退货方向不可确定时返回空，由门禁拒绝执行。</p>
 */
public final class ProcessOperationRegistry {

    public static final String PURCHASE_ORDER = "PURCHASE_ORDER";
    public static final String SALES_ORDER = "SALES_ORDER";
    public static final String PURCHASE_RETURN = "PURCHASE_RETURN";
    public static final String SALES_RETURN = "SALES_RETURN";
    public static final String CREATE = "CREATE";
    public static final String UPDATE = "UPDATE";
    public static final String SUBMIT = "SUBMIT";
    public static final String CANCEL = "CANCEL";

    public static final String PREPARE_PURCHASE = "prepare_purchase_order_draft";
    public static final String UPDATE_PURCHASE = "update_purchase_order_draft";
    public static final String SUBMIT_PURCHASE = "submit_purchase_order";
    public static final String CANCEL_PURCHASE = "cancel_purchase_order";
    public static final String PREPARE_SALES = "prepare_sales_order_draft";
    public static final String UPDATE_SALES = "update_sales_order_draft";
    public static final String SUBMIT_SALES = "submit_sales_order";
    public static final String CANCEL_SALES = "cancel_sales_order";
    public static final String PREPARE_RETURN = "prepare_return_order_draft";
    public static final String UPDATE_RETURN = "update_return_order_draft";
    public static final String SUBMIT_RETURN = "submit_return_order";
    public static final String CANCEL_RETURN = "cancel_return_order";

    private static final Set<String> WRITE_TOOLS = Set.of(
            PREPARE_PURCHASE, UPDATE_PURCHASE, SUBMIT_PURCHASE, CANCEL_PURCHASE,
            PREPARE_SALES, UPDATE_SALES, SUBMIT_SALES, CANCEL_SALES,
            PREPARE_RETURN, UPDATE_RETURN, SUBMIT_RETURN, CANCEL_RETURN);

    public record Binding(String toolName, String processCode, String operationCode) {
    }

    private final IReturnOrderService returnOrders;

    public ProcessOperationRegistry(IReturnOrderService returnOrders) {
        this.returnOrders = returnOrders;
    }

    public boolean isWriteTool(String toolName) {
        return toolName != null && WRITE_TOOLS.contains(toolName);
    }

    /**
     * 解析工具对应的流程与操作。
     *
     * @param toolName 工具名称
     * @param arguments 工具参数（兼容 request 包装）
     * @return 可确定时返回绑定；未知工具、退货方向缺失或查询失败返回空
     */
    public Optional<Binding> resolve(String toolName, Map<String, Object> arguments) {
        if (!isWriteTool(toolName)) {
            return Optional.empty();
        }
        Map<String, Object> args = unwrap(arguments);
        String operation = operationOf(toolName);
        if (PREPARE_PURCHASE.equals(toolName) || UPDATE_PURCHASE.equals(toolName)
                || SUBMIT_PURCHASE.equals(toolName) || CANCEL_PURCHASE.equals(toolName)) {
            return Optional.of(new Binding(toolName, PURCHASE_ORDER, operation));
        }
        if (PREPARE_SALES.equals(toolName) || UPDATE_SALES.equals(toolName)
                || SUBMIT_SALES.equals(toolName) || CANCEL_SALES.equals(toolName)) {
            return Optional.of(new Binding(toolName, SALES_ORDER, operation));
        }
        String returnType = resolveReturnType(operation, args);
        if (returnType == null) {
            return Optional.empty();
        }
        return Optional.of(new Binding(toolName, returnType, operation));
    }

    private String resolveReturnType(String operation, Map<String, Object> args) {
        if (CREATE.equals(operation)) {
            // 仅新建退货草稿允许按可信业务参数 returnType 选择流程。
            return normalizeReturnType(args.get("returnType"));
        }
        // 修改、提交、取消只要存在退货单，一律以数据库既有退货单方向为准，禁止信任模型传入的 returnType。
        String existingDirection = lookupReturnType(text(args.get("returnOrderId")));
        if (existingDirection != null) {
            return existingDirection;
        }
        if (UPDATE.equals(operation)) {
            // 修改缺少可核实退货单时无法确定既有方向，按未知处理而非回退模型参数。
            return null;
        }
        return null;
    }

    private String lookupReturnType(String returnOrderId) {
        if (returnOrders == null || returnOrderId == null || returnOrderId.isBlank()) {
            return null;
        }
        try {
            long id = Long.parseLong(returnOrderId.trim());
            ReturnOrderDetailVo detail = returnOrders.getDetail(id);
            return detail == null ? null : normalizeReturnType(detail.getReturnType());
        } catch (RuntimeException error) {
            return null;
        }
    }

    private static String normalizeReturnType(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim().toUpperCase();
        if (SALES_RETURN.equals(text) || PURCHASE_RETURN.equals(text)) {
            return text;
        }
        return null;
    }

    private static String operationOf(String toolName) {
        if (toolName.startsWith("prepare_")) {
            return CREATE;
        }
        if (toolName.startsWith("update_")) {
            return UPDATE;
        }
        if (toolName.startsWith("submit_")) {
            return SUBMIT;
        }
        if (toolName.startsWith("cancel_")) {
            return CANCEL;
        }
        return "";
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> unwrap(Map<String, Object> arguments) {
        if (arguments == null || arguments.isEmpty()) {
            return Map.of();
        }
        Object nested = arguments.get("request");
        if (nested instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        return arguments;
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value).trim();
    }
}
