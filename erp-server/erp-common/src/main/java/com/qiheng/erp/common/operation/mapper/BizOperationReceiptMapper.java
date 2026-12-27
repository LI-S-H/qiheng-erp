package com.qiheng.erp.common.operation.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.qiheng.erp.common.operation.entity.BizOperationReceipt;
import org.apache.ibatis.annotations.Mapper;

/**
 * 业务操作执行回执数据访问。
 *
 * @author Li
 * @since 2026-12-27
 */
@Mapper
public interface BizOperationReceiptMapper extends BaseMapper<BizOperationReceipt> {

    /** 回执幂等唯一索引名称；冲突判断只认该索引，避免误判其它唯一键异常。 */
    String UNIQUE_INDEX_NAME = "uk_biz_operation_receipt";
}
