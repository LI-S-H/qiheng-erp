package com.qiheng.erp.common.operation;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.qiheng.erp.common.operation.entity.BizOperationReceipt;
import com.qiheng.erp.common.operation.mapper.BizOperationReceiptMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * 通用业务操作回执读写：供采购等业务模块写入、AI 模块只读查询。
 *
 * <p>本类只处理回执持久化，不包含采购校验或 AI 恢复逻辑。</p>
 *
 * @author Li
 * @since 2026-12-27
 */
@Service
public class BizOperationReceiptStore {

    private final BizOperationReceiptMapper mapper;

    /**
     * 注入回执数据访问。
     *
     * @param mapper 回执 Mapper
     */
    public BizOperationReceiptStore(BizOperationReceiptMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * 按用户、操作类型和幂等键查询回执。
     *
     * @param userId 操作用户 ID
     * @param operationType 操作类型
     * @param operationKey 幂等键
     * @return 回执；不存在时返回 null
     */
    public BizOperationReceipt find(long userId, String operationType, String operationKey) {
        return mapper.selectOne(new LambdaQueryWrapper<BizOperationReceipt>()
                .eq(BizOperationReceipt::getUserId, userId)
                .eq(BizOperationReceipt::getOperationType, operationType)
                .eq(BizOperationReceipt::getOperationKey, operationKey));
    }

    /**
     * 插入回执占位行。调用方负责在业务事务内调用，并处理唯一索引冲突。
     *
     * @param receipt 回执占位数据
     */
    public void insertPlaceholder(BizOperationReceipt receipt) {
        mapper.insert(receipt);
    }

    /**
     * 回填业务结果；必须恰好更新一行，否则抛出异常让所在事务回滚。
     *
     * @param receiptId 回执主键
     * @param businessId 业务主键
     * @param businessNo 业务单号
     * @param executionResult 执行结果 JSON 文本
     */
    public void complete(long receiptId, String businessId, String businessNo, String executionResult) {
        int rows = mapper.update(null, new LambdaUpdateWrapper<BizOperationReceipt>()
                .eq(BizOperationReceipt::getId, receiptId)
                .set(BizOperationReceipt::getBusinessId, businessId)
                .set(BizOperationReceipt::getBusinessNo, businessNo)
                .set(BizOperationReceipt::getExecutionResult, executionResult));
        if (rows != 1) {
            throw new IllegalStateException("业务操作回执回填失败，期望更新 1 行，实际 " + rows + " 行");
        }
    }

    /**
     * 判断异常是否由回执幂等唯一索引冲突引起。
     *
     * @param error 数据库异常
     * @return 是回执唯一键冲突返回 true
     */
    public boolean isReceiptConflict(DuplicateKeyException error) {
        return error.getMessage() != null && error.getMessage().contains(BizOperationReceiptMapper.UNIQUE_INDEX_NAME);
    }
}
