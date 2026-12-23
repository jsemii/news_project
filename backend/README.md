# backend (Java 21 / Spring Boot)

뉴스 수집 → AI 구조화 → 직무별 브리핑 생성까지의 파이프라인을 담당.

## 패키지 구조 (`src/main/java/com/jobnews/`)

| 패키지 | 역할 |
|---|---|
| `collector` | RSS 파서 + WebClient + `@Scheduled` 기반 뉴스 수집/원본 저장 |
| `ai` | 수집된 뉴스를 산업/직무 태그, 요약 등으로 구조화 (LLM 연동) |
| `news` | 뉴스 원본/구조화 데이터 도메인 (entity, mapper) |
| `industry` | 산업 도메인 (관세/반도체/AI/금리/고용 등 분류 체계) |
| `job` | 직무 도메인 (사용자가 선택하는 IT 직무 목록) |
| `briefing` | 산업 변화 ↔ 직무 영향을 연결한 맞춤 브리핑 생성/조회 |
| `common` | 공통 예외 처리, 응답 포맷, 유틸 |
| `config` | WebClient, Scheduler, MyBatis, CORS 등 설정 |

## 리소스 구조 (`src/main/resources/`)

- `mapper/` — MyBatis XML 매퍼
- `db/migration/` — DDL / 스키마 초기화 스크립트
- `application.yml` (추후 추가)

## 로컬 실행 (Java 21 + Gemini)

1. `infra/docker/.env`의 DB_PASSWORD와 `backend/.env`의 DB_PASSWORD를 동일하게 설정합니다. 기존 파일이 있으면 덮어쓰지 말고 필요한 항목만 추가하세요.
2. `backend/.env.example`을 참고해 `backend/.env`에 `GEMINI_API_KEY`, `GEMINI_MODEL`과 OAuth2/JWT 설정을 넣습니다. 실제 키는 Git에 올리지 않습니다.
3. 프로젝트 루트에서 DB만 실행합니다: `cd infra/docker && docker compose up -d db`. 로컬 override의 5432 포트 노출이 필요합니다.
4. 별도 터미널에서 `cd backend && export JAVA_HOME=$(/usr/libexec/java_home -v 21) && ./run-local.sh`.
5. 프런트는 별도 터미널에서 `cd frontend && npm ci && npm run dev`. http://localhost:5173 에 접속합니다.

`run-local.sh`는 backend/.env를 환경변수로 읽습니다. 로컬 자동 AI 배치는 기본 중지(`GEMINI_SCHEDULE_CRON=-, DAILY_HIGHLIGHT_SCHEDULE_CRON=-`)하며 수동 분석은 가능합니다. 로그인 공급자의 OAuth 콜백은 로컬 주소 `http://localhost:8080/login/oauth2/code/github` 또는 `/google`을 허용하도록 등록해야 합니다. 기존 운영용 OAuth 앱 설정을 바꿔야 한다면 별도 개발용 OAuth 앱을 권합니다.

Gemini는 Google의 OpenAI 호환 REST 형식만 사용합니다. OpenAI 서버나 OPENAI_API_KEY는 사용하지 않습니다. 모델 이름은 계정에서 사용 가능한 Gemini 모델로 `GEMINI_MODEL`에서 변경할 수 있습니다.

DB 없이 검사: `./gradlew build -x test` 및 `./gradlew test --tests 'com.jobnews.ai.*' --tests 'com.jobnews.collector.*'`.
전체 `./gradlew test`의 Spring 컨텍스트 테스트는 실제 PostgreSQL과 앱 환경변수가 필요하며 기존 DB에 쓰기 작업이 생길 수 있으니 별도 테스트 DB로 실행하세요.


### 로그인 완료 후 이동 주소

`app.login-success-url`은 `LOGIN_SUCCESS_URL` 환경변수를 사용하며, 설정하지 않으면 `/`로 이동합니다.
`./run-local.sh`로 실행하면 기본값은 `http://localhost:5174/`입니다. `backend/.env`에
`LOGIN_SUCCESS_URL`이 있으면 그 값을 우선하므로, Vite가 5173 등 다른 포트로 실행되면
실제 프런트 주소에 맞춰 지정하세요. 설정 변경 후에는 백엔드를 재시작해야 합니다.
이 값은 로그인 성공 후 이동 주소이며 OAuth 공급자에 등록하는 콜백 URL과는 별개입니다.
