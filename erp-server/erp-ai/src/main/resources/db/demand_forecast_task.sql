-- 仅为新建预测任务表的迁移脚本，执行前请按现有部署流程备份并确认目标数据库。
CREATE TABLE IF NOT EXISTS demand_forecast_task (
    id BIGINT NOT NULL COMMENT '雪花任务ID',
    fingerprint CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    product_id BIGINT NOT NULL,
    warehouse_scope VARCHAR(16) NOT NULL,
    warehouse_id BIGINT NULL,
    method VARCHAR(32) NOT NULL,
    forecast_periods INT NOT NULL,
    status VARCHAR(32) NOT NULL,
    is_active TINYINT GENERATED ALWAYS AS (
        CASE WHEN status IN ('PENDING', 'RUNNING') THEN 1 ELSE 0 END
    ) STORED,
    result_json LONGTEXT NULL,
    deadline DATETIME(3) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    started_at DATETIME(3) NULL,
    completed_at DATETIME(3) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_forecast_active (fingerprint,
        (CASE WHEN status IN ('PENDING', 'RUNNING') THEN 1 ELSE NULL END)),
    KEY idx_forecast_fingerprint (fingerprint, status, completed_at, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
