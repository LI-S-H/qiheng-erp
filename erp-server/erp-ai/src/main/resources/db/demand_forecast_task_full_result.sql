-- 旧接口需要未裁剪的完整结果；执行前确认目标开发库并备份 demand_forecast_task。
-- 旧记录保持 NULL：它们只有图表快照，不能伪装成完整结果。
ALTER TABLE demand_forecast_task
    ADD COLUMN full_result_json LONGTEXT NULL COMMENT '单对象预测完整结果，历史图表记录为空';
