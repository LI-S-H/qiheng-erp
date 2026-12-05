# 刷新隔离演示库；数据库重建和 Redis 清空必须分别显式开启。
param(
    [ValidateSet('shift', 'regenerate')][string]$Mode = 'shift',
    [int]$Days = 0,
    [string]$Database = 'erp_demo_v3',
    [string]$Container = 'erp-demo-verify-1203',
    [int]$DbPort = 13308,
    [string]$RedisContainer = 'erp-redis-local',
    [string]$DbUser = 'root',
    [switch]$RebuildDatabase,
    [switch]$ClearRedis,
    [switch]$SkipVerify
)

$ErrorActionPreference = 'Stop'
$generator = $PSScriptRoot
if ([string]::IsNullOrWhiteSpace($env:DEMO_DB_PASSWORD)) {
    throw '请通过 DEMO_DB_PASSWORD 环境变量提供演示数据库口令'
}
if ($Database -notmatch '^[A-Za-z0-9_]+$') {
    throw '数据库名称只能包含字母、数字和下划线'
}
if ($DbUser -notmatch '^[A-Za-z0-9_.@-]+$') {
    throw '数据库用户名包含不支持的字符'
}
if ($ClearRedis -and [string]::IsNullOrWhiteSpace($RedisContainer)) {
    throw '清空 Redis 时必须指定 Redis 容器'
}

# 仅传递环境变量名称给 Docker，避免口令出现在命令行参数中。
$previousMysqlPwd = $env:MYSQL_PWD
$env:MYSQL_PWD = $env:DEMO_DB_PASSWORD
try {
    $currentRaw = (& docker exec -e MYSQL_PWD $Container mysql --host=127.0.0.1 -u $DbUser -N -e "SELECT MAX(DATE(confirmed_at)) FROM $Database.stock_bill")
    if ($LASTEXITCODE -ne 0 -or -not $currentRaw) { throw "无法读取 $Database 当前数据截止日" }
    $cutoff = [datetime]::ParseExact($currentRaw.Trim(), 'yyyy-MM-dd', $null)
    $target = (Get-Date).AddDays(-1).Date
    if ($Days -eq 0) { $Days = [int]($target - $cutoff).TotalDays }
    $needsRebuild = $Mode -eq 'regenerate' -or $Days -ne 0
    if ($needsRebuild -and -not $RebuildDatabase) {
        throw '刷新需要删除并重建目标数据库；确认备份后显式指定 -RebuildDatabase'
    }

    if ($Mode -eq 'regenerate') {
        Write-Host '重新生成数据……'
        Push-Location $generator
        try {
            & python generate_demo_data.py
            if ($LASTEXITCODE -ne 0) { throw '生成失败' }
        } finally { Pop-Location }
        $sqlFile = Join-Path $generator 'out\demo-data-v2.sql'
        $newCutoff = $target
    } else {
        Write-Host "平移现有数据 $Days 天……"
        Push-Location $generator
        try {
            & python shift_demo_dates.py --days $Days
            if ($LASTEXITCODE -ne 0) { throw '日期平移失败' }
        } finally { Pop-Location }
        $sqlFile = Join-Path $generator 'out\demo-data-v2-shifted.sql'
        $newCutoff = $cutoff.AddDays($Days)
    }

    if ($needsRebuild) {
        $schema = Join-Path $generator '..\..\init\01-schema.sql'
        $system = Join-Path $generator '..\..\init\02-system-demo.sql'
        Write-Host "重建并导入 $Database……"
        docker cp $schema "${Container}:/tmp/01.sql"
        if ($LASTEXITCODE -ne 0) { throw '复制 01-schema.sql 失败' }
        docker cp $system "${Container}:/tmp/02.sql"
        if ($LASTEXITCODE -ne 0) { throw '复制 02-system-demo.sql 失败' }
        docker cp $sqlFile "${Container}:/tmp/demo.sql"
        if ($LASTEXITCODE -ne 0) { throw '复制演示数据失败' }
        docker exec -e MYSQL_PWD $Container mysql -u $DbUser -e "DROP DATABASE IF EXISTS $Database; CREATE DATABASE $Database CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;"
        if ($LASTEXITCODE -ne 0) { throw '重建数据库失败' }
        docker exec -e MYSQL_PWD $Container bash -c "mysql --host=127.0.0.1 -u $DbUser $Database < /tmp/01.sql"
        if ($LASTEXITCODE -ne 0) { throw '导入 01-schema.sql 失败' }
        docker exec -e MYSQL_PWD $Container bash -c "mysql --host=127.0.0.1 -u $DbUser $Database < /tmp/02.sql"
        if ($LASTEXITCODE -ne 0) { throw '导入 02-system-demo.sql 失败' }
        docker exec -e MYSQL_PWD $Container bash -c "mysql --host=127.0.0.1 -u $DbUser $Database < /tmp/demo.sql"
        if ($LASTEXITCODE -ne 0) { throw '导入演示数据失败' }
        docker exec -e MYSQL_PWD $Container mysql --host=127.0.0.1 -u $DbUser $Database -e "ANALYZE TABLE sales_order, sales_order_item, purchase_order, purchase_order_item, inbound_bill, inbound_bill_item, outbound_bill, outbound_bill_item, stock_bill, stock_bill_item, warehouse_stock, product, return_order, return_order_item;" | Out-Null
        if ($LASTEXITCODE -ne 0) { throw '更新数据库统计信息失败' }
    }

    Push-Location $generator
    try {
        & python render_verify.py --cutoff $newCutoff.ToString('yyyy-MM-dd')
        if ($LASTEXITCODE -ne 0) { throw '渲染检查脚本失败' }
        if (-not $SkipVerify) {
            $env:DEMO_DB_HOST = '127.0.0.1'
            $env:DEMO_DB_PORT = "$DbPort"
            $env:DEMO_DB_USER = $DbUser
            $env:DEMO_DB_NAME = $Database
            Write-Host '执行业务规则检查……'
            & python verify_all.py
            if ($LASTEXITCODE -ne 0) { throw '数据检查未通过' }
        }
    } finally { Pop-Location }

    if ($ClearRedis) {
        $redisResult = & docker exec $RedisContainer redis-cli -n 1 FLUSHDB
        if ($LASTEXITCODE -ne 0 -or $redisResult -ne 'OK') { throw '清空 Redis 失败' }
    }
    Write-Host "完成：$Database 截止 $($newCutoff.ToString('yyyy-MM-dd'))"
} finally {
    $env:MYSQL_PWD = $previousMysqlPwd
}
