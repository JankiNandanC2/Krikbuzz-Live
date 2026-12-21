# Krikbuzz Live · Architecture

## System Diagram

```mermaid
flowchart LR
    Client["Mobile-First Web PWA<br/>(HTML/CSS/JS + Service Worker)"]
    API["Spring Boot REST API<br/>(/api/auth, /matches, /chat, /ask)"]
    WS["RealtimeHub WebSocket<br/>(/ws?matchId=...&since=...)"]
    Sim["MatchSimulatorService<br/>(2.5s tick, loops demo match)"]
    DB[("H2 / PostgreSQL<br/>(users, matches, ball_events,<br/>predictions, chat_messages)")]
    Redis[("Redis Pub/Sub (Optional G1)<br/>krikbuzz:match:*")]
    LLM["External LLM (Optional)<br/>Gemini / Groq / OpenRouter"]

    Client -->|HTTPS REST + Bearer JWT| API
    Client <-->|WSS /ws| WS
    API --> DB
    Sim --> DB
    Sim -->|broadcast ball/scorecard/summary| WS
    Sim -.->|async non-blocking commentary| LLM
    API -->|grounded Q&A + moderation| LLM
    WS <-.->|REDIS_ENABLED=true| Redis
```

## Data Model

1. **`users`** — `id`, `email` (unique), `password_hash` (BCrypt), `name`, `role` (`fan` | `admin`), `created_at`
2. **`matches`** — `id` (`demo`, `ipl-classic`), `title`, `team_a/b`, `status`, `overs_per_innings`, `current_cycle`, `current_innings`, `target_runs`, `last_seq`, `innings1_summary`, `innings2_summary`, `auto_loop`
3. **`ball_events`** — unique `(match_id, seq)` index. Stores `cycle`, `innings`, `over_num`, `ball_in_over`, `legal`, `runs_batter`, `runs_extras`, `total_runs`, `extra_type`, `wicket`, `wicket_type`, `batter`, `bowler`, `commentary`, `created_at`.
4. **`predictions`** — unique `(match_id, cycle, innings, over_num, user_id)` constraint guarantees zero duplicate predictions even under race conditions. Tracks `bucket`, `actual_runs`, `actual_bucket`, `points_awarded`, `scored`.
5. **`chat_messages`** — indexed by `(match_id, created_at)` for fast recent-history load.

## Key Engineering Decisions & Walkthrough Answers

### 1. How a reconnecting fan gets every missed ball (in order, zero duplicates)
- Every delivery persisted for a match receives a strictly monotonically increasing integer `seq` (`match.lastSeq + 1`). When the `demo` match loops, `currentCycle` increments while **`seq` never resets**.
- On disconnect, the client remembers its `lastSeq` and reconnects to `/ws?matchId=demo&since=<lastSeq>` with exponential backoff.
- Inside `RealtimeHub.afterConnectionEstablished`:
  1. The session enters `replaying = true` state.
  2. All persisted `BallEvent` rows with `seq > since` are queried in ascending order and sent to the client.
  3. Any live ball emitted *during* the DB query is placed in `pendingLive` instead of skipping ahead.
  4. Once replay completes, `pendingLive` is sorted by `seq`, deduplicated against `state.lastSentSeq`, flushed to the socket, and `replaying` flips to `false`.

### 2. How we stop the AI from inventing stats
- **"Ask the match"**: Before calling the LLM, `ScorecardService` computes an authoritative JSON snapshot directly from stored `ball_events`. The system prompt forbids guessing or citing any fact not in the JSON and instructs the model to refuse out-of-scope questions. When no API key is configured, the deterministic fallback parser answers strictly from those computed maps and returns an explicit refusal for off-topic queries (weather, toss, career stats, future predictions).
- **Ball commentary**: Generated strictly from the single delivery JSON (`over`, `batter`, `bowler`, `runs`, `extras`, `wicket`, `score`). An instant deterministic line is broadcast immediately so the live feed is **never blocked** by LLM latency; if an LLM key is set, `CompletableFuture.runAsync` enriches the line out-of-band and sends a `"type": "commentary"` patch event.

### 3. Trade-offs & what breaks first at 100,000 concurrent fans
- **First bottleneck**: Single-instance JVM WebSocket fan-out and TCP file descriptor/memory pressure. At 100k concurrent sockets on one node, synchronous per-session `sendMessage()` iteration becomes CPU/lock bound and a single DB connection pool saturates on reconnect replay storms (`SELECT ... WHERE seq > ?`).
- **How to scale past 100k**:
  - Horizontally scale stateless Spring Boot WS gateway nodes behind a Layer-4/7 load balancer using the built-in **Redis Pub/Sub** bridge (`REDIS_ENABLED=true`) — or Kafka/NATS for durable fan-out.
  - Serve recent ball replay (`seq > lastSeq`) from an in-memory/Redis sorted set (`ZRANGEBYSCORE`) instead of hitting Postgres on every reconnect spike.
  - Offload fan-out writes to non-blocking virtual threads / reactive Netty event loops and batch-coalesce scorecard updates.
  - Move the sliding-window chat rate limiter from in-memory `ConcurrentHashMap` to Redis (`INCR` + `EXPIRE`) so limits remain globally consistent across instances.
