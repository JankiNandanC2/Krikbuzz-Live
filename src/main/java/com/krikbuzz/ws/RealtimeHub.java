package com.krikbuzz.ws;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.krikbuzz.model.BallEvent;
import com.krikbuzz.model.CricketMatch;
import com.krikbuzz.repo.BallEventRepository;
import com.krikbuzz.repo.MatchRepository;
import com.krikbuzz.service.ScorecardService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * High-concurrency WebSocket hub for /ws?matchId=<id>&since=<seq>.
 *
 * Guarantees:
 *  1. Replay-before-live ordering & seq deduplication.
 *  2. Slow-client isolation: each session has a bounded outbound queue drained on a shared
 *     async executor, so one stalled client NEVER delays fan-out to other clients.
 *  3. Optional Redis Pub/Sub scaling (G1) when REDIS_ENABLED=true.
 */
@Component
public class RealtimeHub extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(RealtimeHub.class);
    public static final String REDIS_CHANNEL_PREFIX = "krikbuzz:match:";
    private static final int MAX_OUTBOUND_QUEUE = 128;
    private static final int REPLAY_BATCH_SIZE = 50;

    private final BallEventRepository ballEventRepository;
    private final MatchRepository matchRepository;
    private final ScorecardService scorecardService;
    private final ObjectMapper mapper;
    private final StringRedisTemplate redisTemplate;
    private final boolean redisEnabled;

    private final Map<String, Set<ClientState>> rooms = new ConcurrentHashMap<>();
    private final Map<String, ClientState> sessions = new ConcurrentHashMap<>();
    private final ExecutorService sendExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "ws-send");
        t.setDaemon(true);
        return t;
    });

    public RealtimeHub(
            BallEventRepository ballEventRepository,
            MatchRepository matchRepository,
            ScorecardService scorecardService,
            ObjectMapper mapper,
            @Autowired(required = false) StringRedisTemplate redisTemplate,
            @org.springframework.beans.factory.annotation.Value("${krikbuzz.redis.enabled:false}") boolean redisEnabled) {
        this.ballEventRepository = ballEventRepository;
        this.matchRepository = matchRepository;
        this.scorecardService = scorecardService;
        this.mapper = mapper;
        this.redisTemplate = redisTemplate;
        this.redisEnabled = redisEnabled;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        URI uri = session.getUri();
        String matchId = "demo";
        int since = 0;

        if (uri != null) {
            var params = UriComponentsBuilder.fromUri(uri).build().getQueryParams();
            String m = params.getFirst("matchId");
            if (m != null && !m.isBlank()) matchId = m.trim();
            String s = params.getFirst("since");
            if (s != null && !s.isBlank()) {
                try { since = Math.max(0, Integer.parseInt(s.trim())); }
                catch (NumberFormatException ignored) { since = 0; }
            }
        }

        ClientState state = new ClientState(session, matchId, since);
        sessions.put(session.getId(), state);
        rooms.computeIfAbsent(matchId, k -> new CopyOnWriteArraySet<>()).add(state);

        try {
            // Replay missed balls in batches, waiting for each batch to send directly.
            // Never close a client for being slow while replaying; 128-msg limit applies only to live messages.
            List<BallEvent> missed = ballEventRepository
                    .findByMatchIdAndSeqGreaterThanOrderBySeqAsc(matchId, since);
            for (int i = 0; i < missed.size(); i += REPLAY_BATCH_SIZE) {
                int end = Math.min(missed.size(), i + REPLAY_BATCH_SIZE);
                sendReplayBatch(state, missed.subList(i, end));
            }

            Optional<CricketMatch> matchOpt = matchRepository.findById(matchId);
            if (matchOpt.isPresent()) {
                Map<String, Object> snap = new LinkedHashMap<>();
                snap.put("type", "scorecard");
                snap.put("data", scorecardService.computeScorecard(matchOpt.get()));
                sendDirect(state, mapper.writeValueAsString(snap));
            }
        } catch (Exception e) {
            log.warn("Replay error for session {} match {}: {}", session.getId(), matchId, e.getMessage());
        } finally {
            flushBufferAndGoLive(state);
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        if ("ping".equalsIgnoreCase(message.getPayload().trim())) {
            ClientState state = sessions.get(session.getId());
            if (state != null) enqueue(state, "{\"type\":\"pong\"}");
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        ClientState state = sessions.remove(session.getId());
        if (state != null) {
            Set<ClientState> set = rooms.get(state.matchId);
            if (set != null) set.remove(state);
            state.outbound.clear();
        }
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        afterConnectionClosed(session, CloseStatus.SERVER_ERROR);
    }

    public int getConnectedClientCount(String matchId) {
        Set<ClientState> set = rooms.get(matchId);
        return set == null ? 0 : set.size();
    }

    public int getTotalConnectedClients() {
        return sessions.size();
    }

    public void broadcastEvent(String matchId, Map<String, Object> payload) {
        try {
            String json = mapper.writeValueAsString(payload);
            Integer seq = null;
            if ("ball".equals(payload.get("type")) && payload.get("seq") instanceof Number n) {
                seq = n.intValue();
            }
            if (redisEnabled && redisTemplate != null) {
                try {
                    redisTemplate.convertAndSend(REDIS_CHANNEL_PREFIX + matchId, json);
                    return;
                } catch (Exception e) {
                    log.warn("Redis publish failed, falling back to local fan-out: {}", e.getMessage());
                }
            }
            deliverLocal(matchId, json, seq);
        } catch (Exception e) {
            log.warn("Broadcast serialization error: {}", e.getMessage());
        }
    }

    public void deliverLocal(String matchId, String json, Integer ballSeq) {
        Set<ClientState> set = rooms.get(matchId);
        if (set == null || set.isEmpty()) return;

        for (ClientState state : set) {
            synchronized (state) {
                if (state.replaying) {
                    state.pendingLive.add(new BufferedMessage(json, ballSeq));
                    continue;
                }
                if (ballSeq != null) {
                    if (ballSeq <= state.lastSentSeq) continue;
                    state.lastSentSeq = ballSeq;
                }
            }
            enqueue(state, json);
        }
    }

    private void sendReplayBatch(ClientState state, List<BallEvent> batch) {
        for (BallEvent b : batch) {
            if (!state.session.isOpen()) return;
            int seq = b.getSeq();
            synchronized (state) {
                if (seq <= state.lastSentSeq) continue;
                state.lastSentSeq = seq;
            }
            try {
                String json = mapper.writeValueAsString(scorecardService.ballToDto(b));
                sendDirect(state, json);
            } catch (Exception e) {
                log.warn("Failed to send replay ball seq={}: {}", seq, e.getMessage());
                return;
            }
        }
    }

    private void sendDirect(ClientState state, String json) {
        if (!state.session.isOpen()) return;
        synchronized (state.sendLock) {
            try {
                state.session.sendMessage(new TextMessage(json));
            } catch (Exception e) {
                log.debug("Direct WS send failed for session {}: {}", state.session.getId(), e.getMessage());
            }
        }
    }

    private void flushBufferAndGoLive(ClientState state) {
        List<String> toSend = new ArrayList<>();
        synchronized (state) {
            state.pendingLive.sort(Comparator.comparingInt(m -> m.ballSeq == null ? Integer.MAX_VALUE : m.ballSeq));
            for (BufferedMessage msg : state.pendingLive) {
                if (msg.ballSeq != null) {
                    if (msg.ballSeq <= state.lastSentSeq) continue;
                    state.lastSentSeq = msg.ballSeq;
                }
                toSend.add(msg.json);
            }
            state.pendingLive.clear();
            state.replaying = false;
        }
        for (String json : toSend) {
            enqueue(state, json);
        }
    }

    /**
     * Non-blocking bounded enqueue so a single slow consumer never blocks broadcast to others.
     */
    private void enqueue(ClientState state, String json) {
        if (!state.session.isOpen()) return;
        if (!state.outbound.offer(json)) {
            log.warn("Closing slow WS consumer session={} match={}", state.session.getId(), state.matchId);
            try { state.session.close(CloseStatus.POLICY_VIOLATION.withReason("Slow consumer")); }
            catch (Exception ignored) {}
            return;
        }
        if (state.draining.compareAndSet(false, true)) {
            sendExecutor.execute(() -> drain(state));
        }
    }

    private void drain(ClientState state) {
        try {
            String msg;
            while ((msg = state.outbound.poll()) != null) {
                if (!state.session.isOpen()) break;
                try {
                    synchronized (state.sendLock) {
                        state.session.sendMessage(new TextMessage(msg));
                    }
                } catch (Exception e) {
                    log.debug("WS send failed for session {}: {}", state.session.getId(), e.getMessage());
                    break;
                }
            }
        } finally {
            state.draining.set(false);
            if (!state.outbound.isEmpty() && state.session.isOpen() && state.draining.compareAndSet(false, true)) {
                sendExecutor.execute(() -> drain(state));
            }
        }
    }

    private static final class ClientState {
        final WebSocketSession session;
        final String matchId;
        int lastSentSeq;
        boolean replaying = true;
        final List<BufferedMessage> pendingLive = new ArrayList<>();
        final BlockingQueue<String> outbound = new ArrayBlockingQueue<>(MAX_OUTBOUND_QUEUE);
        final AtomicBoolean draining = new AtomicBoolean(false);
        final Object sendLock = new Object();

        ClientState(WebSocketSession session, String matchId, int since) {
            this.session = session;
            this.matchId = matchId;
            this.lastSentSeq = since;
        }
    }

    private record BufferedMessage(String json, Integer ballSeq) {}
}
