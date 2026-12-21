# Krikbuzz Live · AI Cricket Match Centre

A real-time, mobile-first cricket match centre built with **Java Spring Boot** (WebSockets + JPA + optional Redis Pub/Sub + grounded AI). Fans get sub-second ball updates, guaranteed reconnect replay (`since=<seq>`), over-by-over predictions with a live leaderboard, AI-moderated fan chat, grounded "Ask the match" Q&A (with voice input), AI innings summaries, wicket push notifications, and offline PWA scorecard caching.

---

## Feature Status

| Requirement | Status | Details |
|---|---|---|
| **M1** Auth & roles | ✅ Done | Signup/login with BCrypt hashing, HMAC-SHA256 JWT Bearer tokens, `fan` & `admin` roles enforced server-side |
| **M2** Live feed & data model | ✅ Done | Sequenced `BallEvent` table (`uk_ball_match_seq`), exact runs/wickets/overs (legal balls only)/CRR/RRR |
| **M3** Realtime & replay | ✅ Done | Native WebSocket `/ws?matchId=<id>&since=<seq>`, ordered replay-before-live buffer with deduplication |
| **M4** Predictions & leaderboard | ✅ Done | Buckets `0-5`, `6-10`, `11+`, locked when over starts, DB unique constraint prevents double picks, `+10`/`+3` scoring |
| **M5** Fan chat | ✅ Done | Realtime WS broadcast, sliding-window rate limit (`5 msgs / 10s` → HTTP `429`), AI moderation (`HTTP 422`) |
| **M6** Grounded AI | ✅ Done | Async non-blocking ball commentary + strict data-only "Ask the match" Q&A (Gemini / Groq / OpenRouter + deterministic fallback) |
| **M7** Product quality | ✅ Done | Mobile-first responsive dark UI, loading/empty/error states, ARIA live regions, keyboard focus rings |
| **G1** Redis Pub/Sub scaling | ✅ Done | Optional multi-instance WS fan-out via `REDIS_ENABLED=true` |
| **G2** AI innings summary | ✅ Done | Auto-generated 3-highlight summary card when innings 1 or 2 ends |
| **Bonus** Wicket push alerts | ✅ Done | Browser Notification API toggle for live wickets |
| **Bonus** Offline PWA | ✅ Done | `manifest.webmanifest` + Service Worker caching shell & last scoreboard in `localStorage` |
| **Bonus** Voice "Ask the match" | ✅ Done | Web Speech API microphone button directly wired to `/api/matches/:id/ask` |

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

## Test Logins (Seeded on Boot)

| Role | Email | Password |
|---|---|---|
| **Fan** | `fan@krikbuzz.live` | `Fan@123` |
| **Admin** | `admin@krikbuzz.live` | `Admin@123` |

*(Public signup via `/api/auth/signup` always assigns the `fan` role.)*

---

## Setup & Local Run

Copy `.env.example` to set optional environment variables (PostgreSQL, Redis, Gemini/Groq/OpenRouter keys). **Zero external services are required to run locally** — H2 file-backed persistence and the deterministic grounded AI fallback work out of the box.

```bash
# Run tests
mvn test

# Start the app on http://localhost:8080
mvn spring-boot:run
```

### Docker (Render / Railway / Fly.io)
```bash
docker build -t krikbuzz-live .
docker run -p 8080:8080 -e JWT_SECRET=your-secret krikbuzz-live
```

---

## AI Usage Log

- **Antigravity (Gemini)**: Used to scaffold the Spring Boot 3.4 project structure, design the replay-before-live WebSocket buffering protocol, implement the grounded `AiService` with deterministic fallback and strict anti-hallucination prompts, build the responsive mobile-first PWA client, and write unit tests and documentation. Every endpoint, security check, and contract rule was verified locally against the problem specification.
