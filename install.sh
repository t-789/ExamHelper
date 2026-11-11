#!/usr/bin/env bash
set -euo pipefail

APP_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$APP_DIR"

info() { printf '[ExamHelper] %s\n' "$*"; }
fail() { printf '[ExamHelper] 错误：%s\n' "$*" >&2; exit 1; }

if ! command -v docker >/dev/null 2>&1; then
  fail "未安装 Docker。请先安装 Docker Engine 或 Docker Desktop。"
fi
if ! docker compose version >/dev/null 2>&1; then
  fail "未找到 docker compose 插件。请升级 Docker 或安装 compose 插件。"
fi

if [ ! -f .env ]; then
  info "未找到 .env，将从 .env.example 生成"
  cp .env.example .env
  read -r -p "请输入 LLM API Key（留空则使用离线模式）: " api_key
  if [ -n "$api_key" ]; then
    if sed --version >/dev/null 2>&1; then
      sed -i "s|^EXAMHELPER_LLM_API_KEY=.*|EXAMHELPER_LLM_API_KEY=${api_key}|" .env
    else
      sed -i '' "s|^EXAMHELPER_LLM_API_KEY=.*|EXAMHELPER_LLM_API_KEY=${api_key}|" .env
    fi
  fi
  info "已生成 .env（请勿提交到 git）"
fi

mkdir -p data materials
info "构建并启动容器…"
docker compose up -d --build

port="$(grep -E '^SERVER_PORT=' .env | tail -1 | cut -d= -f2)"
port="${port:-8080}"
url="http://127.0.0.1:${port}/api/health"

info "等待健康检查：${url}"
for i in $(seq 1 60); do
  if curl -fsS "$url" >/dev/null 2>&1; then
    info "启动成功：${url}"
    curl -fsS "$url"
    printf '\n'
    exit 0
  fi
  sleep 2
done

fail "健康检查超时。请执行 docker compose logs examhelper 查看日志；确认端口与安全组后重试。"