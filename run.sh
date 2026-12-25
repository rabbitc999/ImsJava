#!/usr/bin/env bash
# 一键构建并启动示例系统，访问管理端页面。
# 用法：在仓库根目录执行 bash run.sh，停止服务按 Ctrl+C。

set -euo pipefail
cd "$(dirname "$0")"

# 读取 .env 中的环境变量（已设置的环境变量优先）。
if [ -f .env ]; then
  while IFS='=' read -r key value; do
    key="$(printf '%s' "$key" | tr -d '[:space:]')"
    [ -z "$key" ] && continue
    case "$key" in \#*) continue ;; esac
    value="$(printf '%s' "$value" | sed -e 's/^["'"'"']//' -e 's/["'"'"']$//')"
    if [ -z "${!key:-}" ]; then
      export "$key=$value"
    fi
  done < .env
fi

if [ -z "${JAVA_HOME:-}" ]; then
  echo "[run] 未检测到 JAVA_HOME，请先设置 JDK 22 路径" >&2
  exit 1
fi
# 兼容 JAVA_HOME 误指向 bin 目录的情况，统一归一到 JDK 根目录。
JAVA_HOME="${JAVA_HOME%/}"
JAVA_HOME="${JAVA_HOME%/bin}"
export JAVA_HOME

echo "[run] 正在构建服务端与页面…"
./mvnw -B -ntp package -DskipTests

ADMIN_HOST="${IMS_HOST:-127.0.0.1}"
ADMIN_PORT="${IMS_PORT:-8080}"
ENTRY="http://${ADMIN_HOST}:${ADMIN_PORT}"
echo "[run] 正在启动服务端：${ENTRY}"
echo "[run] 身份选择页：${ENTRY}/"
echo "[run] 管理员系统：${ENTRY}/admin/"
echo "[run] 教师系统：${ENTRY}/teacher/"
echo "[run] 学生系统：${ENTRY}/student/"
"$JAVA_HOME/bin/java" -jar target/ims-java-1.0.0.jar "--server.port=${ADMIN_PORT}" "$@"
