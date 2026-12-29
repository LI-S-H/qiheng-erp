# P0 回归基线

- 基线提交：`6ae899e7`（`baseline-head.txt`）
- 工作区状态：`baseline-status.txt`（仅原有未跟踪文档，未修改源码）
- 环境变量：测试进程读取用户级 `ERP_AI_METRIC_OLLAMA_MODEL`、`ERP_AI_DOMAIN_LLM_MODEL`、`ERP_AI_DOMAIN_LLM_CONTEXT`；本机为 `qwen3.5:2b-erp-24k`、`24576`。
- 命令：`mvn -pl erp-search,erp-ai -am test`（日志 `p0-baseline-full-test.log`）
- 结果：`BUILD SUCCESS`（exit 0）。
  - `erp-search`：58 tests，0 failures/errors/skipped。
  - `erp-ai`：933 tests，0 failures/errors，28 skipped（均为既有环境开关/真实 Redis 用例）。
  - 上游依赖模块全部通过：erp-system 2、erp-security 6、erp-product 10、erp-warehouse 5、erp-return 17、erp-purchase 199、erp-common 71。
- 逐条验收表：`acceptance-matrix.md`。
