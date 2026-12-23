# 잡뉴스 (JobNews)

> 같은 뉴스도 **지원 직무의 관점**으로 다시 읽어, 왜 중요하고 어떤 역량과 연결되는지 보여 주는 취업준비생용 AI 뉴스 브리핑 서비스

<p align="center">
  <img src="docs/images/briefing.jpg" width="720" alt="IT전산 직무 브리핑: 뉴스 요약, 왜 중요한가, 핵심 역량">
</p>

| 기간 | 역할 | 상태 |
|---|---|---|
| **v1** 2026-08 | 1인 개발 (기획·백엔드·프론트·배포) | AWS EC2에 배포해 운영한 뒤 종료 (OpenAI API) |
| **v2** 2026-12 | 무료 키로 재현할 수 있게 전환 | Gemini API, [로컬 실행](#로컬-실행) |

`REST API 16개` · `2단계 LLM 파이프라인` · `트러블슈팅 35건`

---

## 한눈에 보기

| | |
|---|---|
| **문제** | 경제·산업 뉴스는 쏟아지지만, 내 지원 직무와 무슨 관련이 있는지 판단하기 어렵다 |
| **해결** | 뉴스를 자동 수집해 요약하고 IT전산·데이터분석·백엔드 관점에서 다시 해석한다 |
| **핵심 기술 포인트** | ① 규칙 필터로 **LLM 호출 절감** ② **원문을 저장하지 않는** 2단계 요약 ③ 원문 대조로 **요약의 사실 오류 수정** |

## 주요 기능

| 기능 | 설명 |
|---|---|
| 뉴스 수집 | RSS 2곳을 30분마다 수집, URL 중복 제거, 실패 시 재시도 |
| 직무별 브리핑 | 직무 탭과 날짜 이동, 직무 중요도가 높은 뉴스를 ⭐로 우선 노출 |
| 오늘의 흐름 | 상위 뉴스를 관통하는 흐름을 한 문장으로 요약 (하루 3회) |
| 로그인 | GitHub·Google OAuth2, HttpOnly 쿠키의 JWT |
| 스크랩·내 리포트 | 스크랩한 뉴스로 관심 산업을 시각화, 목록에서 바로 취소 |
| 관리자 통계 | `ADMIN` 전용 지표 5개 (서버에서 권한 검사) |

| 내 리포트 | 관리자 통계 |
|---|---|
| <img src="docs/images/my-report.jpg" width="420" alt="내 리포트: 스크랩 수와 산업 관심도 차트"> | <img src="docs/images/admin-stats.jpg" width="420" alt="관리자 통계: 산업별 뉴스 건수와 일별 수집 건수"> |

※ 화면은 로컬 실행 환경에서 캡처했습니다.

## 핵심 구현: 비용·저작권·정확성을 함께 설계한 LLM 파이프라인

```
RSS 수집 (제목·링크·발행일만)
   │
   ▼
규칙 필터 ── 오래됨 / 제외 키워드 / 본문 200자 미만 → 사유만 기록, LLM 호출 없음
   │
   ▼
본문 크롤링 (메모리에서만 사용, DB에 저장하지 않음)
   │
   ▼
1단계 LLM: 원문 → 공통 요약 · 중요도(1~10) · 산업 태그
   │
   ▼
2단계 LLM: 1단계 요약 → 직무별 "왜 중요한가" · 핵심 역량 · 직무 중요도
```

> **개선 과정: 프롬프트가 만든 사실 오류**
> - 요약을 원문과 대조해 보니 주체가 "전주시"에서 "정부"로 바뀌고, 원문에 없는 전망이 붙어 있었습니다.
> - 원인은 "시사점을 최소 1문장은 반드시 작성하라"는 제 지시였습니다.
> - 길이보다 정확성을 우선하는 규칙을 넣고 같은 기사를 다시 처리해 확인했습니다. 요약은 짧아졌지만 근거 없는 문장이 사라졌습니다.

## 기술 스택

| 구분 | 사용 기술 |
|---|---|
| Backend | Java 21, Spring Boot 4.1, MyBatis, Spring Security OAuth2, JJWT, WebClient |
| Frontend | React 19, Vite 8, Recharts |
| Data | PostgreSQL 16, Flyway |
| AI·수집 | Gemini API (운영 당시 OpenAI API), ROME, Jsoup |
| Infra | Docker Compose, Nginx, AWS EC2, GitHub Actions, Let's Encrypt |

## 아키텍처

```
브라우저 ─HTTPS→ Nginx ─ "/"                        React 정적 파일
                        └ "/api", "/oauth2", "/login" → Spring Boot ─┬─ PostgreSQL
                                                                     └─ LLM API
                                     Spring Scheduler: 수집 · 분석 · 오늘의 흐름
```

- **같은 출처로 통합**: Nginx가 화면과 API를 함께 서빙해 CORS 설정 없이 동작합니다
- **무상태 인증**: 배포할 때 컨테이너가 다시 만들어져도 로그인이 유지되도록 서버 세션 대신 JWT를 썼습니다
- **배포**: GitHub Actions가 EC2에 접속해 배포합니다. 서버 종료 후에는 수동 실행으로 바꿨습니다

<details>
<summary>ERD</summary>

```mermaid
erDiagram
    news ||--o| news_analysis : "분석 결과"
    news ||--o{ news_industry : "산업 태그"
    news ||--o{ news_job_analysis : "직무별 해석"
    news ||--o| news_filtered_out : "필터 사유"
    news ||--o{ scraps : ""
    users ||--o{ scraps : ""
```

`daily_highlight`는 날짜별 집계 결과를 담는 독립 테이블입니다. `scraps`에는 `UNIQUE(user_id, news_id)`를 걸었습니다.

</details>

<details>
<summary>API 목록 (16개)</summary>

| 구분 | Method · Path |
|---|---|
| 브리핑 | `GET /api/briefings?job=&date=` · `GET /api/briefings/highlight` |
| 인증 | `GET /api/auth/me` · `POST /api/auth/logout` |
| 스크랩 | `POST /api/scraps?newsId=` · `DELETE /api/scraps/{newsId}` · `GET /api/scraps` · `GET /api/scraps/industries` |
| 관리자 통계 | `GET /api/stats/industries` · `daily-collection` · `job-scores` · `filtered` · `signups` |
| 분석·점검 | `POST /api/structuring/run` · `POST /api/structuring/backfill-highlights` · `GET /api/review/summaries` |

상세 명세는 로컬 실행 후 Swagger(`http://localhost:8080/swagger-ui/index.html`)에서 확인할 수 있습니다.

</details>

## 트러블슈팅

전체 기록은 [docs/troubleshooting.md](docs/troubleshooting.md)에 있습니다.

| 문제 | 원인 | 해결 |
|---|---|---|
| 원문이 DB에 계속 남음 (저작권 위험) | 크롤링과 LLM 호출 시점을 나눠 설계 | 분석 직전에 크롤링해 메모리에서만 사용, 원문 컬럼 삭제 |
| 최신 뉴스가 브리핑에 안 보임 | 수집 하루 약 120건, 처리 용량 60건 | 배치를 매시간으로 바꿔 용량을 480건으로 확대 (처리할 뉴스가 없으면 바로 종료) |
| 날짜 탭에 다른 날 기사가 섞임 | 날짜 기준이 AI 분석일 | 발행일(없으면 수집일) 기준으로 변경 |
| 배포 후 배치가 500 에러 | 수동 `ALTER TABLE` 누락 | Flyway를 도입해 스키마 변경을 배포에 포함 |
| 요약에 사실 오류 | 분량을 강제한 프롬프트 | 정확성 우선 규칙 추가 후 재처리로 확인 |

## 로컬 실행

필요한 것: Docker, Java 21, Node.js, Gemini API 키

```bash
git clone https://github.com/jsemii/news_project.git
cd news_project
cp backend/.env.example backend/.env
```

`backend/.env`의 값을 채우고, `infra/docker/.env`를 만들어 같은 `DB_PASSWORD`를 넣습니다.

DB를 로컬에서 접속할 수 있도록 포트를 열고 실행합니다. 이 override 파일은 Git에 포함하지 않으므로 처음 한 번 만듭니다.

```bash
printf 'services:\n  db:\n    ports:\n      - "5432:5432"\n' > infra/docker/docker-compose.override.yml
(cd infra/docker && docker compose up -d db)
```

터미널 1에서 백엔드, 터미널 2에서 프론트를 실행합니다.

```bash
cd backend && ./run-local.sh
```

```bash
cd frontend && npm ci && npm run dev
```

수집은 자동으로 시작됩니다. 분석은 다음 명령으로 실행합니다.

```bash
curl -X POST http://localhost:8080/api/structuring/run
```

<details>
<summary>설정 참고</summary>

- 5432 포트가 이미 사용 중이면 override의 왼쪽 포트를 바꾸고 `backend/.env`에 `DB_PORT`를 지정합니다.
- 서버가 켜지려면 `JWT_SECRET`(32자 이상)과 GitHub·Google OAuth 값이 필요합니다.
- OAuth 앱의 콜백 URL은 `http://localhost:8080/login/oauth2/code/github`(Google은 `/google`)로 등록합니다.
- 로그인 후 이동 주소는 `LOGIN_SUCCESS_URL`로 정합니다. Vite 주소에 맞춰 지정하세요 (예: `http://localhost:5173/`).
- 무료 한도를 아끼기 위해 자동 분석은 기본으로 꺼져 있습니다. `GEMINI_SCHEDULE_CRON`으로 켭니다.
- 관리자 화면은 DB에서 `role`을 `ADMIN`으로 바꾼 뒤 다시 로그인하면 열립니다.

```bash
docker exec news-briefing-db psql -U appuser -d news_briefing -c "UPDATE users SET role='ADMIN' WHERE provider='github'"
```

</details>

## 회고

- **핵심부터 완성**: 수집 → AI 구조화 → 브리핑을 먼저 안정화한 뒤 로그인, 통계, 스크랩을 얹었습니다.
- **코드 밖의 문제가 더 자주 막았다**: 로컬에서 되던 코드가 EC2에서는 시간대, 메모리, 디스크 때문에 실패했습니다. 컨테이너가 healthy라는 것만으로는 새 코드가 정상 동작한다고 볼 수 없었습니다.
- **개발 방식**: Claude Code를 활용했습니다. 프로젝트 규칙을 문서로 고정하고, 설계안을 검토해 승인한 뒤 구현하게 했으며, 실제 서버에서 확인한 결과만 완료로 인정했습니다. Gemini 전환과 이후 수정에는 Codex도 사용했습니다.

**다음에 한다면**: 수동 분석 API에 `ADMIN` 권한 적용 · 큐 기반 비동기 처리 · API 통합 테스트
