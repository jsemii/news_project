#!/usr/bin/env bash
# 백엔드 로컬 진입점: 비밀값을 출력하지 않고 .env를 환경변수로 로드해 Spring을 실행합니다.
set -euo pipefail
cd "$(dirname "$0")"
if [[ ! -f .env ]]; then
    echo 'backend/.env.example을 backend/.env로 복사하고 값을 채워 주세요.' >&2
    exit 1
fi
set -a
source .env
set +a
for variable in DB_PASSWORD GEMINI_API_KEY JWT_SECRET GITHUB_CLIENT_ID GITHUB_CLIENT_SECRET GOOGLE_CLIENT_ID GOOGLE_CLIENT_SECRET; do
    if [[ -z "${!variable:-}" ]]; then
        echo "backend/.env에 ${variable} 설정이 필요합니다." >&2
        exit 1
    fi
done
# 호스트에서 실행하므로 Docker 내부 서비스 이름(db)이 아니라 localhost를 사용합니다.
# 로컬 로그인 성공 후 Vite로 이동합니다. .env에서 지정한 주소가 있으면 우선합니다.
export LOGIN_SUCCESS_URL="${LOGIN_SUCCESS_URL:-http://localhost:5174/}"
export DB_HOST=localhost
export GEMINI_SCHEDULE_CRON="${GEMINI_SCHEDULE_CRON:--}"
export DAILY_HIGHLIGHT_SCHEDULE_CRON="${DAILY_HIGHLIGHT_SCHEDULE_CRON:--}"
exec ./gradlew bootRun "$@"
