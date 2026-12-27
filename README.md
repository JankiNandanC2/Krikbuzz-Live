# Krikbuzz Live · Real-Time Cricket Match Centre with AI

A real-time, mobile-first cricket match centre built with **Java Spring Boot 3.4.5** (native WebSockets + JPA + optional Redis Pub/Sub + grounded AI). Fans get sub-second ball updates, guaranteed reconnect replay (`since=<seq>`), authentic two-batter strike rotation, over-by-over predictions with a live leaderboard, AI-moderated fan chat, grounded "Ask the match" Q&A (with voice input), AI innings summaries, wicket push notifications, and offline PWA scorecard caching.

---

## Feature Status

| Requirement | Status | Details |
|---|---|---|
| **M1** Auth & roles | ✅ Done | Signup/login with BCrypt hashing, HMAC-SHA256 JWT Bearer tokens, `fan` & `admin` roles enforced server-side. Prod fail-fast validator (`StartupSecurityValidator`) rejects weak/default `JWT_SECRET` or `ADMIN_PASSWORD`. |
| **M2** Live feed & data model | ✅ Done | Sequenced `BallEvent` table (`uk_ball_match_seq`), exact runs/wickets/overs (legal balls only), CRR/RRR, singular/plural grammar (`1 ball`), and real two-batter strike rotation. |
| **M3** Realtime & replay | ✅ Done | Native WebSocket `/ws?matchId=<id>&since=<seq>`, post-commit broadcasts, ordered replay-before-live buffer with dedup, bounded per-session outbound queues (slow-client isolation), and per-match mutex preventing duplicate `seq`. |
| **M4** Predictions & leaderboard | ✅ Done | Buckets `0-5`, `6-10`, `11+`, locked when the over starts, DB unique constraint prevents double picks, automatic end-of-over scoring (`+10` exact, `+3` adjacent). |
| **M5** Fan chat | ✅ Done | Realtime WS broadcast, sliding-window rate limit (`5 msgs / 10s` → HTTP `429`), AI moderation (`HTTP 422`) tuned to avoid false positives on cricket terms (`die`, `mc`, `bc`, `MCG`). |
| **M6** Grounded AI | ✅ Done | Rate-limited async non-blocking ball commentary + strict data-only "Ask the match" Q&A (matches player names before generic `"score"` word). Supports Groq (`openai/gpt-oss-120b`), Gemini (`gemini-3.6-flash`), OpenRouter, or deterministic fallback. |
| **M7** Product quality | ✅ Done | Cricbuzz-style responsive UI (light default + dark mode toggle), SVG icons, sticky mobile scoreboard + tabs directly below, loading/empty/error states, ARIA live regions, keyboard focus rings. |
| **G1** Redis Pub/Sub scaling | ✅ Done | Multi-instance WS fan-out via `REDIS_ENABLED=true` with runnable `docker-compose.yml` (`app1` + `app2` + Nginx + Redis + Postgres). |
| **G2** AI innings summary | ✅ Done | Instant grounded 3-highlight summary on innings end, enriched asynchronously by LLM when configured. |
| **Bonus** Wicket push alerts | ✅ Done | Browser Notification API toggle for live wickets (skipped during historical replay). |
| **Bonus** Offline PWA | ✅ Done | `manifest.webmanifest` + Service Worker (`krikbuzz-live-v3`) caching shell & last scoreboard in `localStorage`. |
| **Bonus** Voice "Ask the match" | ✅ Done | Web Speech API microphone button wired directly to `/api/matches/:id/ask`. |

---

## Required API & WebSocket Contract

- `GET /api/health` → `{ "status": "ok" }`
- `POST /api/auth/signup` `{email, password, name}` → `{ "token": "...", "user": {...} }`
- `POST /api/auth/login` `{email, password}` → `{ "token": "...", "user": {...} }`
- `GET /api/matches`
- `GET /api/matches/:id/balls?since=<seq>` → `{ "balls": [...] }`
- `WebSocket /ws?matchId=<id>&since=<seq>` — every ball message has `"type": "ball"` and strictly increasing integer `"seq"`
- `POST /api/matches/:id/predictions` `{innings, over, bucket}` (`0-5`, `6-10`, `11+`)
- `GET /api/matches/:id/leaderboard`
- `POST /api/matches/:id/chat` `{text}` (`429` rate-limit, `422` moderation)
- `POST /api/matches/:id/ask` `{question}` → `{ "answer": "..." }`
- `POST /api/matches/:id/simulate` (admin only — `401`/`403` otherwise)

---

## Accounts & Production Security

- **Public signup** (`/api/auth/signup`) always assigns the least-privileged `fan` role.
- **Seeded local fan account:** `fan@krikbuzz.live` / `Fan@123` (configurable via `DEMO_FAN_EMAIL` / `DEMO_FAN_PASSWORD`).
- **Admin account:** Configured via `ADMIN_EMAIL` / `ADMIN_PASSWORD`. Never shown in the UI.
- In production (`SPRING_PROFILES_ACTIVE=prod` or `APP_ENV=production`), startup **fails fast** if `JWT_SECRET` (min 32 chars) or `ADMIN_PASSWORD` is missing or left at a dev default.

---

## Setup & Local Run

Copy `.env.example` to set optional environment variables (PostgreSQL, Redis, Gemini/Groq/OpenRouter keys). **Zero external services are required to run locally** — H2 file-backed persistence and the deterministic grounded AI fallback work out of the box.

```bash
# Run all 11 unit + integration tests (includes 50-client WS <1s fan-out & concurrent /simulate test)
mvn test

# Start locally on http://localhost:8080
mvn spring-boot:run

# Run live smoke test against local or deployed URL
./scripts/smoke-test.ps1 -BaseUrl "http://localhost:8080"
```

### Multi-Instance Scaling Stack (G1: 2 Instances + Redis + Postgres + Nginx)
```bash
docker compose up --build
```
Starts `app1` (simulator enabled) and `app2` (simulator disabled) behind Nginx on `http://localhost:8080`, sharing PostgreSQL and Redis Pub/Sub.

### Single-Container Deployment (Render / Railway / Fly.io)
> **Supabase / Neon Note:** Use **Session pooler (port `5432`)** on Supabase (avoid IPv6-only direct hosts on free-tier PaaS) and convert the URI to JDBC format (`jdbc:postgresql://...`).

```bash
docker build -t krikbuzz-live .
docker run -p 8080:8080 \
  -e SPRING_PROFILES_ACTIVE=prod \
  -e DATABASE_URL="jdbc:postgresql://<host>:5432/<db>?sslmode=require" \
  -e DATABASE_USERNAME="<user>" \
  -e DATABASE_PASSWORD="<password>" \
  -e JWT_SECRET="<64-char-random-secret>" \
  -e ADMIN_PASSWORD="<strong-admin-password>" \
  -e GROQ_API_KEY="<optional-groq-key>" \
  -e GROQ_MODEL="openai/gpt-oss-120b" \
  krikbuzz-live
```

---

## Testing Summary

- **`KrikbuzzCoreTests` (10 unit tests):** legal-ball scorecard math, singular `"1 ball"` grammar, two-batter strike rotation, prediction bucket scoring, sliding-window rate limiter, moderation false-positive regression (`die`, `mc`, `bc`, `MCG`), player-name priority in Ask fallback, commentary LLM rate limit, prod fail-fast validator, and JWT tamper detection.
- **`ContractIntegrationTests` (full end-to-end suite):** every required REST endpoint, RBAC (`401`/`403`), prediction lock & duplicate defense (`409`), moderation (`422`), rate limit (`429`), grounded Ask & refusal, WS ordered replay, **50 concurrent WS clients receiving a live ball in < 1s**, and **8 concurrent `/simulate` requests producing unique monotonic `seq` values**.

---

## AI Usage Log

- **Antigravity (Gemini)**: Used to scaffold the Spring Boot 3.4 project structure, design the replay-before-live WebSocket buffering protocol and bounded slow-client queue, implement the grounded `AiService` with deterministic fallback and strict anti-hallucination prompts, build the responsive Cricbuzz-style PWA client with SVG icons, and write unit/integration tests and documentation. All fixes and contract rules were verified locally via `mvn test` and live server checks.
