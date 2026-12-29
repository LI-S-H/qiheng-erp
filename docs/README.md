# 启衡 ERP 文档

本目录以当前项目代码及 2026-11-21 数据库结构为依据，按使用场景组织。

| 主题 | 入口 | 内容 |
|---|---|---|
| 架构设计 | [架构文档](architecture/README.md) | 系统组件、传统业务、AI 和模块关系 |
| 数据库 | [数据库资料](database/README.md) | 表、字段、索引、业务关联、初始化与模拟数据 |
| 部署与运维 | [部署说明](deployment/README.md) | 本地、Docker、配置与运行维护 |
| 开发规范 | [开发规范](development/README.md) | 后端、前端、数据库、接口和 Git |
| 测试 | [测试资料](testing/README.md) | 前端、后端、业务集成测试与证据 |
| 接口契约 | [OpenAPI](api/erp-openapi.yaml) | 请求、响应和接口约定，需与代码核对 |
| 当前状态 | [代码状态与待核实事项](current-status.md) | 已有入口及仍需验证的能力 |
| 后续规划 | [库存健康与补货建议](plans/inventory-replenishment.md)、[智能体业务知识体系](plans/ai-business-knowledge.md) | 待实现设计及后续任务 |

结构与初始化 SQL 已在隔离环境验证；目标环境的登录、权限、业务行为、供应商评分及生产部署仍需分别验收。系统初始化与模拟数据仅供测试，正式环境应另行准备账号和配置。
