#!/usr/bin/env bash
set -euo pipefail
umask 077

APP_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$APP_DIR"
info() { printf '[ExamHelper] %s\n' "$*"; }
fail() { printf '[ExamHelper] 错误：%s\n' "$*" >&2; exit 1; }

command -v docker >/dev/null 2>&1 || fail "未安装 Docker，请先安装 Docker Engine 或 Docker Desktop。"
command -v curl >/dev/null 2>&1 || fail "未安装 curl，请先安装 curl。"
docker compose version >/dev/null 2>&1 || fail "未找到 docker compose 插件。"
docker info >/dev/null 2>&1 || fail "Docker 引擎未启动或当前用户无访问权限，请启动 Docker 并重试。"

# Compose 单引号值可保留 $、#、&、反斜杠等字符；禁止用 sed 拼接密钥。
set_env() {
  local key="$1" value="$2" tmp_file escaped_value="" char index
  for ((index=0; index<${#value}; index++)); do
    char="${value:index:1}"
    if [ "$char" = "'" ]; then escaped_value+="\\'"; else escaped_value+="$char"; fi
  done
  tmp_file="$(mktemp "${APP_DIR}/.env.tmp.XXXXXX")"
  awk -v key="$key" 'index($0, key "=") != 1 {print}' .env > "$tmp_file"
  printf "%s='%s'\n" "$key" "$escaped_value" >> "$tmp_file"
  mv "$tmp_file" .env
}

if [ ! -f .env ]; then
  info "从 .env.example 创建配置"
  cp .env.example .env
  if [ -n "${EXAMHELPER_LLM_API_KEY:-}" ]; then
    set_env EXAMHELPER_LLM_API_KEY "$EXAMHELPER_LLM_API_KEY"
  elif [ -t 0 ]; then
    read -r -s -p "请输入 LLM API Key（可留空，索引/生成将不可用）: " api_key
    printf '\n'
    [ -z "$api_key" ] || set_env EXAMHELPER_LLM_API_KEY "$api_key"
  fi
fi
chmod 600 .env

# 用 Compose 的实际解析结果校验配置，兼容环境变量覆盖和带特殊字符的密码。
# 输出只写入权限受限的临时文件，不将密钥打印到终端。
config_file="$(mktemp "${TMPDIR:-/tmp}/examhelper-config.XXXXXX")"
trap 'rm -f "$config_file"' EXIT
refresh_config() { docker compose config > "$config_file"; }
config_value() {
  awk -v key="$1" '$1 == key ":" {$1=""; sub(/^ +/, ""); print; exit}' "$config_file"
}
refresh_config
admin_password="$(config_value EXAMHELPER_ADMIN_PASSWORD)"
if [ -z "$admin_password" ] || [ "$admin_password" = '""' ] || [ "$admin_password" = "''" ]; then
  if [ -t 0 ]; then
    while true; do
      read -r -s -p "设置管理员初始密码（至少 8 位）: " admin_password
      printf '\n'
      [ "${#admin_password}" -ge 8 ] || { info "密码至少需要 8 位"; continue; }
      read -r -s -p "再次输入管理员密码: " admin_confirm
      printf '\n'
      [ "$admin_password" = "$admin_confirm" ] && break
      info "两次密码不一致"
    done
    set_env EXAMHELPER_ADMIN_PASSWORD "$admin_password"
    refresh_config
  else
    fail "请在 .env 或环境变量设置 EXAMHELPER_ADMIN_PASSWORD（用于首次启动创建管理员账号，管理用户与额度）。"
  fi
fi
api_key="$(config_value EXAMHELPER_LLM_API_KEY)"
if [ -z "$api_key" ] || [ "$api_key" = '""' ] || [ "$api_key" = "''" ]; then
  info "未配置 API Key：可以登录及上传资料，但索引/生成不可用。"
fi

mkdir -p data materials
info "构建镜像并启动容器（镜像内 Maven 打包，无需本地 Java/Maven）…"
docker compose up -d --build
info "等待本次容器健康检查…"
for ((i=0; i<60; i++)); do
  container_id="$(docker compose ps -q examhelper)"
  if [ -n "$container_id" ]; then
    health="$(docker inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$container_id")"
    if [ "$health" = healthy ]; then
      mapping="$(docker compose port examhelper 8080)"
      port="${mapping##*:}"
      info "启动成功：http://localhost:${port}/"
      info "普通用户可直接打开页面注册使用；如需管理用户和调整额度，可使用管理员账户（默认 admin）登录后台。"
      exit 0
    fi
    if [ "$health" = unhealthy ] || [ "$health" = exited ]; then
      fail "容器启动失败，请执行 docker compose logs --tail=100 examhelper 查看日志。"
    fi
  fi
  sleep 2
done
fail "健康检查超时，请执行 docker compose logs --tail=100 examhelper 查看日志。"
