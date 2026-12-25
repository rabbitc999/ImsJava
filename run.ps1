# 一键构建并启动示例系统，访问管理端页面。
# 用法：在仓库根目录执行 .\run.ps1，停止服务按 Ctrl+C。

$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

if (Test-Path .env) {
  foreach ($line in Get-Content .env) {
    if ($line -match '^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.+?)\s*$') {
      $key = $Matches[1]
      if (-not [Environment]::GetEnvironmentVariable($key)) {
        [Environment]::SetEnvironmentVariable($key, $Matches[2].Trim('"', "'"))
      }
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

Write-Host '[run] 正在构建服务端与页面…'
./mvnw -B -ntp package -DskipTests
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$hostName = if ($env:IMS_HOST) { $env:IMS_HOST } else { '127.0.0.1' }
$port = if ($env:IMS_PORT) { $env:IMS_PORT } else { '8080' }
$entry = "http://${hostName}:${port}"
Write-Host "[run] 正在启动服务端：$entry"
Write-Host "[run] 身份选择页：$entry/"
Write-Host "[run] 管理员系统：${entry}/admin/"
Write-Host "[run] 教师系统：${entry}/teacher/"
Write-Host "[run] 学生系统：${entry}/student/"
$java = Join-Path $javaHome 'bin\java.exe'
& $java -jar 'target/ims-java-1.0.0.jar' "--server.port=$port" @args
exit $LASTEXITCODE
