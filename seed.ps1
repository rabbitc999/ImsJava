# 一次性重置并导入毕业论文示例测试数据：清空数据库全部业务表后重新导入。
# 用法：.\seed.ps1 [可选参数 --url ... --file ...]
# 预计耗时：首次运行含编译约 10～60 秒，纯数据导入通常 2～10 秒（较慢机器可能更久）。

$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

Write-Host '[seed] 本操作会清空当前数据库的全部业务数据并重新导入示例测试数据。'
Write-Host '[seed] 请先停止正在运行的服务（run.sh / run.ps1），避免导入期间发生并发写入。'
Write-Host '[seed] 预计耗时：首次运行含编译约 10～60 秒，纯数据导入通常 2～10 秒（较慢机器可能更久）。'
Write-Host '[seed] 这是一次性操作，运行配置不会启用自动导入。'

if (Test-Path .env) {
  foreach ($line in Get-Content .env) {
    if ($line -match '^\s*DATABASE_URL\s*=\s*(.+?)\s*$' -and -not $env:DATABASE_URL) {
      $env:DATABASE_URL = $Matches[1].Trim('"', "'")
    }
  }
}

# 兼容 JAVA_HOME 误指向 bin 目录的情况，统一归一到 JDK 根目录。
$javaHome = $env:JAVA_HOME.TrimEnd('\', '/')
if ($javaHome -match '[\\/]bin$') { $javaHome = Split-Path -Path $javaHome -Parent }
$env:JAVA_HOME = $javaHome
if (-not (Test-Path -LiteralPath (Join-Path $javaHome 'bin\java.exe'))) {
  throw '未检测到 JAVA_HOME，请先设置 JDK 22 路径'
}

./mvnw -B -ntp package -DskipTests
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
./mvnw -B -ntp dependency:build-classpath -Dmdep.outputFile=target/seed.cp
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$java = Join-Path $javaHome 'bin\java.exe'
$cp = "target/classes;$(Get-Content target/seed.cp -Raw)"
& $java -cp $cp 'com.rabbitc.ims.server.config.SeedImporter' @args
exit $LASTEXITCODE
