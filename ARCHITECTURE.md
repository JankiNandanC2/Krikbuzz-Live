# Krikbuzz Live · Architecture

## System Diagram

```mermaid
flowchart LR
    Client["Mobile-First Web PWA<br/>(Cricbuzz UI + Service Worker v3)"]
    API["Spring Boot REST API<br/>(/api/auth, /matches, /chat, /ask)"]
    WS["RealtimeHub WebSocket<br/>(/ws?matchId=...&since=...)<br/>Bounded per-session queues"]
    Sim["MatchSimulatorService<br/>(2.5s continuous tick, per-match lock)"]
    DB[("H2 (local) / PostgreSQL (prod)<br/>users, matches, ball_events,<br/>predictions, chat_messages")]
    Redis[("Redis Pub/Sub (Optional G1)<br/>krikbuzz:match:*")]
    LLM["External LLM (Optional)<br/>Groq (openai/gpt-oss-120b) / Gemini / OpenRouter"]

    Client -->|HTTPS REST + Bearer JWT| API
    Client <-->|WSS /ws| WS
    API --> DB
    Sim --> DB
    Sim -->|post-commit broadcast| WS
    Sim -.->|async rate-limited commentary & summary| LLM
    API -->|grounded Q&A + moderation| LLM
    WS <-.->|REDIS_ENABLED=true| Redis
```

## Data Model

1. **`users`** — `id`, `email` (unique index), `password_hash` (BCrypt), `name`, `role` (`fan` | `admin`), `created_at`
2. **`matches`** — `id` (`demo`), `title`, `team_a/b`, `status`, `overs_per_innings`, `current_cycle`, `current_innings`, `target_runs`, `last_seq`, `innings1_summary`, `innings2_summary`, `auto_loop`
3. **`ball_events`** — unique `(match_id, seq)` constraint + composite index `(match_id, cycle, innings, seq)`. Stores `cycle`, `innings`, `over_num`, `ball_in_over`, `legal`, `runs_batter`, `runs_extras`, `total_runs`, `extra_type`, `wicket`, `wicket_type`, `batter`, `bowler`, `commentary`, `created_at`.
4. **`predictions`** — unique `(match_id, cycle, innings, over_num, user_id)` constraint guarantees zero duplicate predictions even under concurrent requests. Tracks `bucket`, `actual_runs`, `actual_bucket`, `points_awarded`, `scored`.
5. **`chat_messages`** — indexed by `(match_id, created_at)` for fast recent-history load.

## Key Engineering Decisions & Walkthrough Answers

### 1. How a reconnecting fan gets every missed ball (in order, zero duplicates)
- Every delivery persisted for a match receives a strictly monotonically increasing integer `seq` (`match.lastSeq + 1`). When the `demo` match finishes and loops immediately (no >3s pause), `currentCycle` increments while **`seq` never resets**.
- A per-match mutex (`matchLocks`) serializes scheduled simulator ticks and manual admin `/simulate` calls so two threads can never allocate the same `seq`.
- `TransactionTemplate` commits the DB transaction *before* queuing any WebSocket broadcasts, so clients never receive a push for uncommitted data.
- On disconnect, the client remembers its `lastSeq` and reconnects to `/ws?matchId=demo&since=<lastSeq>` with exponential backoff.
- Inside `RealtimeHub.afterConnectionEstablished`:
  1. The session enters `replaying = true` state.
  2. All persisted `BallEvent` rows with `seq > since` are queried in ascending order and enqueued via `state.outbound` while advancing `state.lastSentSeq`.
  3. Any live ball emitted *during* the DB query is placed in `pendingLive` instead of skipping ahead.
  4. Once replay completes, `pendingLive` is sorted by `seq`, deduplicated against `state.lastSentSeq`, enqueued in order, and `replaying` flips to `false`.
- **Slow-client isolation:** Each session owns a bounded `ArrayBlockingQueue` (128 messages) drained by an async executor (`ws-send`). A stalled 3G client cannot block fan-out to other clients; if its queue overflows, only that slow session is closed.

### 2. Real cricket state & strike rotation
- `ScorecardService.computeCurrentCrease()` replays the ordered `ball_events` for the active innings to derive both **striker** and **non-striker**:
  - Odd batter runs (`1`, `3`, `5`) rotate strike.
  - End of over (6th legal delivery) rotates strike.
  - On a wicket, the next batter in the lineup replaces the dismissed batter.
- Overs count **legal deliveries only** (`WD` and `NB` do not advance `legalBalls`). Status text handles singular/plural grammar (`"1 run in 1 ball"`).

### 3. How we stop the AI from inventing stats
- **"Ask the match"**: Before calling the LLM, `ScorecardService` computes an authoritative JSON snapshot directly from stored `ball_events`. The system prompt forbids guessing or citing any fact not in the JSON and instructs the model to refuse out-of-scope questions. When no API key is configured, `deterministicAsk()` matches **player names (word boundary) before generic keywords** like `"score"` (so `"What did Kohli score?"` returns Virat Kohli's stats, not the team score) and refuses off-topic queries.
- **Ball commentary & innings summaries**: Instant grounded lines are broadcast immediately so the live feed is **never blocked** by LLM latency. If an LLM key is configured, `CompletableFuture.runAsync` enriches commentary (rate-limited to `AI_COMMENTARY_MAX_PER_MIN`, default `10/min` for free-tier safety) and innings summaries asynchronously via patch events. Empty LLM replies and HTTP errors are logged at `WARN` level.
- **Moderation guardrails**: Fast regex blocks abuse with HTTP `422` without false-positive blocking normal cricket words (`die`, `mc`, `bc`, `MCG`), followed by optional LLM toxicity check.

### 4. Production hardening & fail-fast startup
- `StartupSecurityValidator` aborts startup when `SPRING_PROFILES_ACTIVE=prod` (or `APP_ENV=production`) if `JWT_SECRET` is missing, shorter than 32 chars, or left at the dev default, or if `ADMIN_PASSWORD` is missing or left at `Admin@123`.
- No admin credentials are displayed anywhere in the frontend UI.
- `RealtimeHub` only publishes to Redis when `REDIS_ENABLED=true`, preventing wasted connection attempts on single-instance deployments.

### 5. Trade-offs & what breaks first at 100,000 concurrent fans
- **First bottleneck**: Single-instance JVM TCP file descriptors/memory and DB connection pool pressure during reconnect replay storms (`SELECT ... WHERE seq > ?`).
- **How to scale past 100k**:
  - Horizontally scale stateless Spring Boot WS gateway nodes behind Nginx/ALB using the built-in **Redis Pub/Sub** bridge (`REDIS_ENABLED=true` — see `docker-compose.yml`).
  - Serve recent ball replay (`seq > lastSeq`) from a Redis Sorted Set (`ZRANGEBYSCORE`) instead of hitting Postgres on every reconnect spike.
  - Move the sliding-window chat rate limiter from in-memory `ConcurrentHashMap` to Redis (`ZADD` + `ZREMRANGEBYSCORE` + `ZCARD` + `EXPIRE`) so limits are globally consistent across instances.
  - Switch to virtual threads / reactive Netty event loops and send compact score diffs rather than full scorecards on every ball.
