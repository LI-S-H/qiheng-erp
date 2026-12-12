# Linux Docker 部署

本指南面向 Ubuntu 22.04 上的隔离测试或演示环境，使用 Docker Compose 运行 ERP、MySQL、Redis 和 RocketMQ。应用从本地源码构建；自动发布由使用者自行配置。部署使用持久化卷，以下初始化步骤只适用于新的空数据库。

## 1. 准备环境

参照 [Docker 官方 Ubuntu 安装指南](https://docs.docker.com/engine/install/ubuntu/)安装 Docker Engine 和 Compose 插件，并准备 Git、Python 3、OpenSSL 和 `flock`。确认 Docker 服务可用：

```bash
sudo apt update
sudo apt install -y ca-certificates curl git python3 openssl util-linux unzip
docker --version
docker compose version
sudo docker info >/dev/null && echo 'Docker 可用'
```

把本仓库的完整源码放到 Linux 机器，并进入仓库根目录。准备镜像来源和 Maven、npm 网络访问；可通过 `deploy/docker/.env.example` 中的镜像配置替换为可用来源。示例镜像站不保证所有环境均可访问。

## 2. 初始化私有配置和基础服务

首次执行以下命令，在 `/opt/qiheng-erp` 创建私有配置、基础设施 Compose 文件和管理入口；已有配置不会重置：

```bash
sudo bash deploy/docker/deploy.sh init
sudo nano /opt/qiheng-erp/config/.env
```

直接修改 `/opt/qiheng-erp/config/.env`，核对 `MYSQL_DATABASE`、`MYSQL_USER`、镜像地址、子网和端口；已初始化后，改仓库模板不会更新服务器配置。脚本首次生成独立的 MySQL root、应用和 Redis 密码；不要将该文件提交到仓库。`DOCKER_SOCKET_GID` 填写以下命令输出的组号：

该配置文件会同时被 Bash 和 Docker Compose 读取。自行设置密码时，建议使用足够长的随机字母数字组合；包含 `$`、引号等特殊字符时，需确认两者解析结果一致，避免认证失败。

```bash
stat -c '%g' /var/run/docker.sock
```

默认 `WEB_BIND=127.0.0.1`、`WEB_PORT=8088`，只允许服务器本机访问。需要其他访问范围时，按实际网络调整并做好访问控制。若 `172.30.21.0/24` 与已有网络冲突，首次启动前同时修改 `INFRA_SUBNET` 和 `BROKER_IP`。

准备基础镜像并启动基础服务，脚本会等待 Broker 注册并创建项目需要的 Topic：

```bash
sudo bash /opt/qiheng-erp/bin/deploy.sh pull-images
sudo bash /opt/qiheng-erp/bin/deploy.sh infra-up
```

完成后检查：

```bash
sudo bash /opt/qiheng-erp/bin/deploy.sh status
```

任何命令报错时先排查；不要删除数据卷重试。已初始化的基础配置不会随源码更新自动覆盖。

## 3. 初始化空测试库

确认目标是新的空业务数据库，再按 [空测试库初始化说明](../database/init/README.md) 准备结构、系统测试数据和 AI 表及字段元数据。若使用部署脚本导入，可将三份 SQL 按顺序合并到新的私有临时文件，再交给 `import-db`：

```bash
init_sql=$(mktemp "$HOME/erp-init.XXXXXXXX.sql")
cat docs/database/init/01-schema.sql \
    docs/database/init/02-system-demo.sql \
    docs/database/init/03-ai-metadata.sql > "$init_sql"
sudo bash /opt/qiheng-erp/bin/deploy.sh import-db "$init_sql"
```

系统账号仅供测试，正式环境需自行设计账号与密码。业务演示数据、规则验证、Redis 编号同步和可选 AI 会话数据见 [模拟数据说明](../database/demo-data/README.md)；不要重复导入或将演示数据直接覆盖已有业务库。AI 表关系数据的来源和适用范围也需根据该说明核对。

### 可选：导入业务演示数据

在完成上述空库初始化、应用尚未启动时，解压当前版本的演示包并导入业务数据。`demo_data.sql` 只导入一次；如果导入失败，不要盲目重复执行：

```bash
demo_dir=$(mktemp -d "$HOME/erp-demo.XXXXXXXX")
unzip -q docs/database/demo-data/demo-data-bundle.zip -d "$demo_dir"
sudo docker exec -i qiheng-erp-infra-mysql-1 \
  sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql --default-character-set=utf8mb4 -uroot "$MYSQL_DATABASE"' \
  < "$demo_dir/demo_data.sql"
sudo docker exec qiheng-erp-infra-mysql-1 \
  sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql --default-character-set=utf8mb4 -uroot "$MYSQL_DATABASE" -e "ANALYZE TABLE sales_order, sales_order_item, purchase_order, purchase_order_item, inbound_bill, inbound_bill_item, outbound_bill, outbound_bill_item, stock_bill, stock_bill_item, warehouse_stock, product, return_order, return_order_item"'
sudo docker exec -i qiheng-erp-infra-mysql-1 \
  sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql --default-character-set=utf8mb4 -uroot "$MYSQL_DATABASE"' \
  < "$demo_dir/verify-data.sql"
```

`ANALYZE TABLE` 更新导入后相关表的统计信息；检查输出中各项 `errors` 均为 0。现有演示包的同步工具是 PowerShell 脚本；Linux 用户可在业务写入停止时执行下面的等价同步命令。示例数据库名为 `erp`，如果 `MYSQL_DATABASE` 使用其他名称，请替换命令中 `erp`。命令比较数据库最大值和 Redis 当前值，保留较大值；出错时保持停写，排查后可重试。同步完成后应在同一业务日期恢复写入，跨日期后重新同步。

```bash
sudo bash -s -- erp <<'ERP_SYNC'
#!/usr/bin/env bash
set -euo pipefail
# 仅在应用写入停止后执行；数据库名称显式传入，防止误同步。
db=${1:?请提供目标数据库名}
[[ $db =~ ^[a-zA-Z0-9_]+$ ]] || { echo '数据库名无效' >&2; exit 1; }
mysql_container=${MYSQL_CONTAINER:-qiheng-erp-infra-mysql-1}
redis_container=${REDIS_CONTAINER:-qiheng-erp-infra-redis-1}
mysql_query() {
  docker exec "$mysql_container" sh -c 'test -n "$MYSQL_ROOT_PASSWORD" || exit 2; MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql --batch --skip-column-names -uroot "$1" -e "$2"' sh "$db" "SET time_zone='+08:00'; $1"
}
day=$(mysql_query "SELECT DATE_FORMAT(CURRENT_DATE,'%Y%m%d')")
[[ $day =~ ^[0-9]{8}$ ]] || { echo '无法获取数据库日期' >&2; exit 1; }
lua="local v=redis.call('GET',KEYS[1]); local n=tonumber(ARGV[1]); if v and not tonumber(v) then return redis.error_reply('existing sequence is not numeric') end; if not v or tonumber(v)<n then redis.call('SET',KEYS[1],n); return n end; return tonumber(v)"
sync() {
  local key=$1 query=$2 n result max=99999
  case "$key" in product:code|warehouse:code) max=999999 ;; customer:code|supplier:code) max=9999 ;; esac
  n=$(mysql_query "$query")
  [[ $n =~ ^[0-9]+$ ]] || { echo "数据库返回无效编号: $key" >&2; return 1; }
  result=$(docker exec "$redis_container" sh -c 'test -n "$REDIS_PASSWORD" || exit 2; export REDISCLI_AUTH="$REDIS_PASSWORD"; exec redis-cli --raw EVAL "$1" 1 "$2" "$3"' sh "$lua" "$key" "$n")
  [[ $result =~ ^[0-9]+$ ]] && (( result >= n )) || { echo "Redis 编号同步失败: $key" >&2; return 1; }
  (( result < max )) || { echo "编号号段已耗尽: $key；请保持停写并检查" >&2; return 1; }
  printf '%s 数据库=%s 同步后=%s\n' "$key" "$n" "$result"
}
sync 'product:code' "SELECT COALESCE(MAX(CAST(SUBSTRING(product_code,2) AS UNSIGNED)),0) FROM product WHERE product_code REGEXP '^P[0-9]{6}$'"
sync 'customer:code' "SELECT COALESCE(MAX(CAST(SUBSTRING(customer_code,2) AS UNSIGNED)),0) FROM customer WHERE customer_code REGEXP '^C[0-9]{4}$'"
sync 'supplier:code' "SELECT COALESCE(MAX(CAST(SUBSTRING(supplier_code,2) AS UNSIGNED)),0) FROM supplier WHERE supplier_code REGEXP '^S[0-9]{4}$'"
sync 'warehouse:code' "SELECT COALESCE(MAX(CAST(SUBSTRING(warehouse_code,3) AS UNSIGNED)),0) FROM warehouse WHERE warehouse_code REGEXP '^WH[0-9]{6}$'"
while read -r prefix table col; do
  sync "bill:no:$prefix:$day" "SELECT COALESCE(MAX(CAST(RIGHT($col,5) AS UNSIGNED)),0) FROM $table WHERE $col REGEXP '^${prefix}${day}[0-9]{5}$'"
done <<'EOF'
PO purchase_order purchase_no
SO sales_order sales_no
IB inbound_bill inbound_no
OB outbound_bill outbound_no
SL stock_bill bill_no
PR return_order return_no
SR return_order return_no
SC supplier_score_change_log batch_no
SE system_exception exception_no
EOF
[[ $(mysql_query "SELECT DATE_FORMAT(CURRENT_DATE,'%Y%m%d')") == "$day" ]] || { echo '同步跨越业务日期，请保持停写并重试' >&2; exit 1; }
ERP_SYNC
```

`03-ai-metadata.sql` 仅含可查询表和字段，关系数据在演示包的 `ai-demo/ai-demo-data.sql` 中，与演示会话放在一起。需要业务表关系而不需要会话时，可按下面命令单独提取；完整导入 `ai-demo/` 时会话、经验和关系会一起写入。没有关系数据不代表所有查询不能运行，但 AI 无法使用这些关系元数据。

对于本仓库当前版本，以下命令从仓库中的演示 SQL 只提取关系 INSERT，不导入会话或经验。仅在关系表为空的新测试库执行：

```bash
(
set -e
relation_sql=$(mktemp "$HOME/erp-ai-relations.XXXXXXXX.sql")
python3 - "$relation_sql" <<'PY'
import pathlib, re, sys
source = pathlib.Path('docs/database/demo-data/ai-demo/ai-demo-data.sql').read_text(encoding='utf-8')
match = re.search(r'INSERT INTO `ai_data_table_relation`\s*\(.*?;\s*', source, re.S)
if not match:
    raise SystemExit('没有找到关系数据，请检查演示 SQL 版本')
pathlib.Path(sys.argv[1]).write_text('SET NAMES utf8mb4;\n' + match.group(0), encoding='utf-8')
PY
sudo docker exec -i qiheng-erp-infra-mysql-1 \
  sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql --default-character-set=utf8mb4 -uroot "$MYSQL_DATABASE"' \
  < "$relation_sql"
sudo docker exec qiheng-erp-infra-mysql-1 \
  sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot "$MYSQL_DATABASE" -e "SELECT COUNT(*) AS relations FROM ai_data_table_relation"'
)
```

当前演示数据应得到 29 条关系。该数据描述业务表之间的关系，不包含真实凭据；如果 SQL 文件版本发生变化，先重新审查并验证字段兼容性。

## 4. 准备预测沙箱；可选启用 AI

工作台商品需求预测使用独立 Python 沙箱，**即使 `ERP_AI_ENABLED=false` 也需要先准备镜像**。在仓库根目录构建：

```bash
sudo docker build -f deploy/docker/Dockerfile.ai-sandbox \
  -t erp-ai-sandbox:local .
```

后端通过宿主机 Docker Socket 创建沙箱，拥有较高的宿主管理权限；只在授权的隔离环境使用。构建需要访问基础镜像及 Python 依赖，沙箱专用网络和资源限制应在目标环境验证。镜像固定 `numpy 1.26.4`、`pandas 2.2.3`、`scipy 1.17.1`、`lightgbm 4.5.0`；LightGBM 预测依赖这些版本，升级前先用回测确认结果。使用已有数据库时，应单独确认 `demand_forecast_task` 结构并制定升级、备份方案，不用空库初始化脚本覆盖存量数据；旧 `demand_forecast_result` 已停止使用；批量接口移除后不再有 `demand_forecast_batch` 表。

分析智能体使用独立的双容器池（`erp.ai.python.analysis-pool-size=2`），与预测池隔离。镜像内固定分析用户 `analysis`（UID/GID 64100），构建时会检查占用；分析代码以该用户运行，任务结束清理进程和可写文件，清理无法确认时销毁并主动补回，不能把未确认干净的容器交给下一任务。每个后端实例各自维护池队列，不提供跨实例锁。

工作台预测等待链路超时从短到长为：任务截止与等待截止（默认 420s）< 服务端 HTTP 等待（450s）< 反向代理 `proxy_read_timeout`（600s）< 前端请求超时（660s）。分析智能体 `forecastDemand` 的工具等待默认 300s，会早于任务截止返回；超时只结束本次等待，任务继续执行，重试按计算指纹复用。调整任一配置时必须保持该顺序，否则会出现任务仍在执行但请求已断开。

`demand_forecast_task.full_result_json` 是历史版本遗留字段，当前服务不再读写。已有库保留原列即可，不需要为升级补列；只有回滚到旧版本且该列缺失时，才按 [demand_forecast_task_full_result.sql](../../erp-server/erp-ai/src/main/resources/db/demand_forecast_task_full_result.sql) 处理。

### 可选：启用 AI

在私有 `.env` 中启用 `ERP_AI_ENABLED`，配置 `DEEPSEEK_API_KEY`、`OPENAI_COMPAT_BASE_URL`、`OPENAI_COMPAT_MODEL_PRO` 和 `OPENAI_COMPAT_MODEL_FLASH`。其中 `DEEPSEEK_API_KEY` 是当前代码使用的密钥变量名，也用于 OpenAI 兼容接口；密钥不要写进源码或日志。

为 AI 创建与 `.env` 中 `ERP_AI_SQL_USERNAME` 和 `ERP_AI_SQL_PASSWORD` 相同的独立账号。以下以默认数据库 `erp` 和账号 `erp_ai_ro` 为例：先进入 MySQL，再在交互提示符中替换示例密码；实际库名和账号若已修改，也应相应修改：

```bash
sudo docker exec -it qiheng-erp-infra-mysql-1 sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot'
```

```sql
CREATE USER 'erp_ai_ro'@'%' IDENTIFIED BY '替换为独立强密码';
GRANT SELECT ON `erp`.* TO 'erp_ai_ro'@'%';
SHOW GRANTS FOR 'erp_ai_ro'@'%';
```

输入 `exit` 返回终端。若账号已存在，应先检查权限和密码状态，不要重复创建或直接覆盖；之后用该账号验证数据库连接。

```bash
sudo bash -c '
  set -a; source /opt/qiheng-erp/config/.env; set +a
  docker exec -e MYSQL_DATABASE -e ERP_AI_SQL_USERNAME -e ERP_AI_SQL_PASSWORD \
    qiheng-erp-infra-mysql-1 sh -c '\''
      MYSQL_PWD="$ERP_AI_SQL_PASSWORD" exec mysql -h 127.0.0.1 -u"$ERP_AI_SQL_USERNAME" "$MYSQL_DATABASE" -Nse "SELECT CURRENT_USER(), DATABASE()"
    '\''
'
```

通用 Python 分析复用上面准备的沙箱镜像；AI 数据查询仍需前述只读账号。

## 5. 初始化技能目录并启动应用

当前 Compose 把 `/opt/qiheng-erp/skills` 只读挂载到容器 `/app/skills`。首次使用时，从当前源码初始化目录；如果目录已经存在且与基线不一致，工具会停止并提示检查，不直接覆盖：

```bash
sudo python3 deploy/docker/skills-sync.py apply \
  "$PWD/erp-server/skills" /opt/qiheng-erp/skills /opt/qiheng-erp/state/skills
```

手动构建并启动应用。以下使用 `manual` 作为本次镜像标签；基础服务网络必须已由第 2 步创建：

```bash
sudo env APP_VERSION=manual docker compose \
  --env-file /opt/qiheng-erp/config/.env \
  -p qiheng-erp-app -f deploy/docker/compose.app.yaml \
  up -d --build --wait
```

首次构建需要 Maven、npm 和镜像仓库可达。源码、配置或技能更新后的构建和发布由使用者自行安排；直接使用 Compose 不会自动同步 Git 仓库。技能目录由管理员维护，文件变动由后端按配置周期检查；同步过程中不要同时手工编辑。

## 6. 验证与维护

在服务器浏览器访问 `http://127.0.0.1:8088`，验证登录、业务查询和所需 AI 功能。查看应用状态和日志：

```bash
sudo env APP_VERSION=manual docker compose \
  --env-file /opt/qiheng-erp/config/.env \
  -p qiheng-erp-app -f deploy/docker/compose.app.yaml ps
sudo docker logs --tail 100 qiheng-erp-app-server-1
```

健康检查不替代业务验收。MySQL、Redis、RocketMQ、AI 数据集及分析结果使用各自的数据卷；应用升级和容器重建不会自动迁移或回退数据库。按实际需要制定备份、迁移和恢复计划，避免使用删除数据卷的命令排查问题。不要在公开文档、日志或截图中暴露私有配置和敏感业务数据。
