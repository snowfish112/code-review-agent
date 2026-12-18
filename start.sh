#!/usr/bin/env bash
# ============================================================
#  Code Review Agent 一键启动（macOS / Linux）
#  运行：bash start.sh            使用默认模型 qwen2.5-coder:7b
#        bash start.sh 模型名     换模型，如 bash start.sh deepseek-coder-v2
#        bash start.sh --check    只体检环境，不启动服务
#  首次运行请先给执行权限：chmod +x start.sh
# ============================================================

set -u

MODEL="qwen2.5-coder:7b"
CHECKONLY=0
for arg in "$@"; do
  if [ "$arg" = "--check" ]; then
    CHECKONLY=1
  elif [ "$MODEL" = "qwen2.5-coder:7b" ]; then
    MODEL="$arg"
  fi
done

PORT="${PORT:-8080}"
OLLAMA_URL="${OLLAMA_URL:-http://127.0.0.1:11434}"

echo
echo "============================================================"
echo "  Code Review Agent 一键启动"
echo "  模型 : $MODEL"
echo "  地址 : http://localhost:$PORT"
echo "============================================================"
echo

fail() { echo; echo "[X] 启动失败，请先解决上面的问题"; exit 1; }
http_code() { curl -s -o /dev/null -w "%{http_code}" "$1" 2>/dev/null || echo "000"; }

# ---------- 1. JDK ----------
if ! command -v java >/dev/null 2>&1; then
  echo "[X] 未检测到 java，请先安装 JDK 17+ ： https://adoptium.net"
  fail
fi
JAVAVER=$(java -version 2>&1 | head -1 | sed -E 's/.*"([^"]+)".*/\1/')
JAVAMAJOR=$(echo "$JAVAVER" | cut -d. -f1)
if [ "${JAVAMAJOR:-0}" -lt 17 ] 2>/dev/null; then
  echo "[X] JDK 版本过低（$JAVAVER），需要 17+ ： https://adoptium.net"
  fail
fi
echo "[OK] JDK $JAVAVER"

# ---------- 2. Maven ----------
if ! command -v mvn >/dev/null 2>&1; then
  echo "[X] 未检测到 Maven，请先安装 3.8+ ： https://maven.apache.org"
  fail
fi
echo "[OK] Maven"

# ---------- 3. Ollama ----------
if ! command -v ollama >/dev/null 2>&1; then
  echo "[X] 未检测到 Ollama，请先安装 ： https://ollama.com/download"
  fail
fi
echo "[OK] Ollama"

# ---------- 4. Ollama 服务 ----------
if [ "$(http_code "$OLLAMA_URL/api/tags")" != "200" ]; then
  echo "[!] Ollama 服务未运行，正在后台启动..."
  ollama serve >/dev/null 2>&1 &
  TRY=0
  while [ "$(http_code "$OLLAMA_URL/api/tags")" != "200" ]; do
    TRY=$((TRY+1))
    if [ "$TRY" -ge 30 ]; then
      echo "[X] Ollama 启动超时，请手动运行 ollama serve 后重试"
      fail
    fi
    sleep 1
  done
fi
echo "[OK] Ollama 服务已就绪"

# ---------- 5. 模型 ----------
if ollama list 2>/dev/null | grep -qiF "$MODEL"; then
  echo "[OK] 模型 $MODEL 已就绪"
elif [ "$CHECKONLY" = "1" ]; then
  echo "[!] 模型 $MODEL 未安装，首次启动时会自动拉取"
else
  echo "[!] 本地没有模型 $MODEL，开始拉取（约 4.7GB，请耐心）..."
  ollama pull "$MODEL" || fail
  echo "[OK] 模型 $MODEL 已就绪"
fi

# ---------- 6. 体检模式 ----------
if [ "$CHECKONLY" = "1" ]; then
  echo
  echo "============================================================"
  echo "  环境体检完成：全部通过，可以正常启动"
  echo "  运行 bash start.sh 即可启动服务"
  echo "============================================================"
  exit 0
fi

# ---------- 7. 端口占用提醒 ----------
if [ "$(http_code "http://127.0.0.1:$PORT/api/review/progress")" = "200" ]; then
  echo "[!] 端口 $PORT 已有服务在跑，可能上一实例未关闭"
fi

# ---------- 8. 启动应用 ----------
echo
echo "[!] 正在编译并启动服务（首次约 1-2 分钟）..."
mvn spring-boot:run -Dspring-boot.run.arguments="--server.port=$PORT --spring.ai.ollama.chat.model=$MODEL" &
APP_PID=$!

# ---------- 9. 等服务就绪后开浏览器 ----------
TRY=0
while [ "$(http_code "http://127.0.0.1:$PORT/api/review/progress")" != "200" ]; do
  TRY=$((TRY+1))
  if [ "$TRY" -ge 90 ]; then
    echo "[X] 服务启动超时，请检查上面的编译日志"
    kill "$APP_PID" 2>/dev/null
    fail
  fi
  sleep 2
done

echo "[OK] 服务已就绪，正在打开浏览器..."
URL="http://localhost:$PORT/"
if command -v open >/dev/null 2>&1; then
  open "$URL"           # macOS
elif command -v xdg-open >/dev/null 2>&1; then
  xdg-open "$URL"       # Linux
else
  echo "  请手动打开 $URL"
fi

echo
echo "============================================================"
echo "  启动成功！"
echo "  - 使用：浏览器已打开 http://localhost:$PORT"
echo "  - 停止：按 Ctrl+C，或 kill $APP_PID"
echo "  - 换模型：bash start.sh 模型名，如 bash start.sh deepseek-coder-v2"
echo "  - 体检：bash start.sh --check"
echo "============================================================"
wait "$APP_PID"
