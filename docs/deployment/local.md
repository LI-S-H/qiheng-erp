# 本地开发环境

适用于 Windows 等开发机器上的隔离开发或演示环境。后端需要 Java 21、Maven 和项目依赖的 MySQL、Redis、RocketMQ；前端需要 Node.js、npm。服务器容器方式见 [Linux Docker 部署](docker.md)。

1. 准备独立的数据库和基础服务，确认版本、连接和账号权限。空测试库可参考[初始化文件](../database/init/README.md)。不要连接真实业务库进行演示或集成测试。
2. 后端以 `erp-server/erp-admin` 为启动入口。在自己的私有环境配置中设置数据库、Redis、MQ 与按需启用的 AI 服务；不要把账号、密码和私有地址复制到公开文档。`application.yml` 默认启用 `dev` 配置，启动前应核实当前 profile 的实际连接目标，必要时通过环境变量或私有配置覆盖。AI 取数使用单独的只读数据库账号；模型密钥和地址在本地私有配置中设置。

   从 `erp-server` 目录启动时，也可以创建不会提交的 `erp-server/.env.db.yaml`，填写 `SPRING_DATASOURCE_PASSWORD` 和 `ERP_AI_SQL_PASSWORD` 两个 YAML 字段。文件不存在时可通过环境变量提供；真实数据库集成测试可通过 `ERP_IT_JDBC_PASSWORD` 指定密码。

   下面是 PowerShell 会话中的配置示例；地址、用户名按本机实际服务修改，交互输入密码不会将它们写入仓库文件。示例覆盖开发配置中已有的连接地址，使用前请确保数据库和 MQ 已准备好所需结构及 Topic：

   ```powershell
   $env:SPRING_DATASOURCE_URL = 'jdbc:mysql://127.0.0.1:3306/erp?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai'
   $env:SPRING_DATASOURCE_USERNAME = 'erp'
   $env:SPRING_DATASOURCE_PASSWORD = Read-Host '请输入本地数据库密码'
   $env:SPRING_DATA_REDIS_HOST = '127.0.0.1'
   $env:SPRING_DATA_REDIS_PORT = '6379'
   $env:SPRING_DATA_REDIS_PASSWORD = Read-Host '请输入本地 Redis 密码'
   $env:ROCKETMQ_NAME_SERVER = '127.0.0.1:9876'
   ```

   这些变量只影响当前 PowerShell 及其启动的进程，关闭窗口后需要重新设置。`Read-Host` 默认会在输入时显示内容，请在私有终端操作。

   如需启用 AI，再在同一终端配置以下项目；只读用户需先在目标数据库中建立并授予 `SELECT`。模型地址和名称应填写所使用的兼容服务实际值：

   ```powershell
   $env:ERP_AI_ENABLED = 'true'
   $env:ERP_AI_SQL_DATASOURCE_URL = 'jdbc:mysql://127.0.0.1:3306/erp?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai'
   $env:ERP_AI_SQL_DATASOURCE_USERNAME = 'erp_ai_ro'
   $env:ERP_AI_SQL_DATASOURCE_PASSWORD = Read-Host '请输入 AI 只读账号密码'
   $env:DEEPSEEK_API_KEY = Read-Host '请输入模型 API 密钥'
   $env:OPENAI_COMPAT_BASE_URL = '替换为兼容接口地址'
   $env:OPENAI_COMPAT_MODEL_PRO = '替换为 Pro 模型名称'
   $env:OPENAI_COMPAT_MODEL_FLASH = '替换为 Flash 模型名称'
   ```
3. 在 `erp-server/` 构建启动模块及其依赖，之后启动生成的 JAR：

   ```bash
   mvn -pl erp-admin -am package -DskipTests
   java -jar erp-admin/target/erp-admin-1.0.0-SNAPSHOT.jar
   ```

   JAR 名称中的版本以当前 POM 和实际构建产物为准。打包时跳过测试不代表测试通过。主配置中的后端默认端口为 `8081`，实际端口以启动配置为准。
4. 在另一个终端进入 `erp-web/`，执行 `npm ci`，设置代理后运行开发服务器。以下为 PowerShell 示例，后端使用 `8081` 时：

   ```powershell
   npm ci
   $env:VITE_PROXY_TARGET = 'http://127.0.0.1:8081'
   npm run dev
   ```

   Vite 默认端口为 `5173`；仓库的 `.env.development` 将代理目标设为 `http://localhost:8081`，若该配置和环境变量均未提供，代码回退到本机 `8080`。前端 `/api` 前缀由代理去除。
5. 用隔离测试账号验证登录及相关业务；如导入模拟数据，按[模拟数据包说明](../database/demo-data/README.md)检查数据库版本、导入、校验及 Redis 序列同步。**工作台商品需求预测即使不启用 AI，也需要 Python 沙箱镜像及后端对 Docker 的访问能力。** 在仓库根目录构建镜像后，验证一次预测：

   ```powershell
   docker build -f deploy/docker/Dockerfile.ai-sandbox -t erp-ai-sandbox:local .
   ```

   启用 AI 时，从 `erp-server` 目录启动可使用默认的 `./skills`；通用 Python 分析也使用该沙箱。镜像固定 `numpy 1.26.4`、`pandas 2.2.3`、`scipy 1.17.1`、`lightgbm 4.5.0`，LightGBM 预测依赖这些版本。已有业务库需确认 `demand_forecast_task` 结构已按目标版本建立；`full_result_json` 是历史遗留字段，当前服务不再读写，不需要为升级补列。不要直接套用空库初始化脚本覆盖数据。

本指南不提供固定密码或实际服务器地址。启动成功仅表示进程可访问，不代表业务测试通过。
