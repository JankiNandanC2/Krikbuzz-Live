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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * High-concurrency WebSocket hub for /ws?matchId=<id>&since=<seq>.
 *
 * Replay-before-live guarantee:
 *  1. When a client connects with since=<seq>, it is registered with replaying=true and a buffer queue.
 *  2. All persisted balls with seq > since are streamed in strictly ascending seq order.
 *  3. Any live ball emitted during replay is buffered, deduplicated against lastSentSeq, then flushed in order.
 *  4. Finally replaying=false and all subsequent live messages flow directly in < 10ms.
 *
 * Optional Redis Pub/Sub (G1):
 *  If REDIS_ENABLED=true, broadcastToMatch() publishes to Redis channel "krikbuzz:match:<id>"
 *  and every instance delivers to its local WebSocket sessions.
 */
@Component
public class RealtimeHub extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(RealtimeHub.class);
    public static final String REDIS_CHANNEL_PREFIX = "krikbuzz:match:";

    private final BallEventRepository ballEventRepository;
    private final MatchRepository matchRepository;
    private final ScorecardService scorecardService;
    private final ObjectMapper mapper;
    private final StringRedisTemplate redisTemplate; // nullable when Redis disabled

    private final Map<String, Set<ClientState>> rooms = new ConcurrentHashMap<>();
    private final Map<String, ClientState> sessions = new ConcurrentHashMap<>();

    public RealtimeHub(
            BallEventRepository ballEventRepository,
            MatchRepository matchRepository,
            ScorecardService scorecardService,
            ObjectMapper mapper,
            @Autowired(required = false) StringRedisTemplate redisTemplate) {
        this.ballEventRepository = ballEventRepository;
        this.matchRepository = matchRepository;
        this.scorecardService = scorecardService;
        this.mapper = mapper;
        this.redisTemplate = redisTemplate;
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
                try {
                    since = Math.max(0, Integer.parseInt(s.trim()));
                } catch (NumberFormatException ignored) {
                    since = 0;
                }
            }
        }

        ClientState state = new ClientState(session, matchId, since);
        sessions.put(session.getId(), state);
        rooms.computeIfAbsent(matchId, k -> new CopyOnWriteArraySet<>()).add(state);

        // Replay missed balls in ascending seq order BEFORE releasing live buffer
        try {
            List<BallEvent> missed = ballEventRepository
                    .findByMatchIdAndSeqGreaterThanOrderBySeqAsc(matchId, since);
            for (BallEvent b : missed) {
                sendBallIfNew(state, scorecardService.ballToDto(b), b.getSeq());
            }

            // Also send current scorecard snapshot so newly connected UI renders instantly
            Optional<CricketMatch> matchOpt = matchRepository.findById(matchId);
            if (matchOpt.isPresent()) {
                Map<String, Object> snap = new LinkedHashMap<>();
                snap.put("type", "scorecard");
                snap.put("data", scorecardService.computeScorecard(matchOpt.get()));
                sendRaw(state, mapper.writeValueAsString(snap));
            }
        } catch (Exception e) {
            log.warn("Replay error for session {} match {}: {}", session.getId(), matchId, e.getMessage());
        } finally {
            flushBufferAndGoLive(state);
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        // Respond to lightweight client heartbeats ("ping" -> {"type":"pong"})
        String payload = message.getPayload();
        if ("ping".equalsIgnoreCase(payload.trim())) {
            ClientState state = sessions.get(session.getId());
            if (state != null) {
                sendRaw(state, "{\"type\":\"pong\"}");
            }
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        ClientState state = sessions.remove(session.getId());
        if (state != null) {
            Set<ClientState> set = rooms.get(state.matchId);
            if (set != null) {
                set.remove(state);
            }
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
            if (redisTemplate != null) {
                try {
                    redisTemplate.convertAndSend(REDIS_CHANNEL_PREFIX + matchId, json);
                    return;
                } catch (Exception e) {
                    log.debug("Redis publish failed, falling back to local fan-out: {}", e.getMessage());
                }
            }
            deliverLocal(matchId, json, seq);
        } catch (Exception e) {
            log.warn("Broadcast serialization error: {}", e.getMessage());
        }
    }

    /**
     * Called locally or by the Redis Pub/Sub subscriber on every instance.
     */
    public void deliverLocal(String matchId, String json, Integer ballSeq) {
        Set<ClientState> set = rooms.get(matchId);
        if (set == null || set.isEmpty()) return;

        for (ClientState state : set) {
            if (ballSeq != null) {
                synchronized (state) {
                    if (state.replaying) {
                        state.pendingLive.add(new BufferedMessage(json, ballSeq));
                    } else if (ballSeq > state.lastSentSeq) {
                        state.lastSentSeq = ballSeq;
                        sendRawLocked(state, json);
                    }
                }
            } else {
                synchronized (state) {
                    if (state.replaying) {
                        state.pendingLive.add(new BufferedMessage(json, null));
                    } else {
                        sendRawLocked(state, json);
                    }
                }
            }
        }
    }

    private void sendBallIfNew(ClientState state, Map<String, Object> dto, int seq) {
        try {
            String json = mapper.writeValueAsString(dto);
            synchronized (state) {
                if (seq > state.lastSentSeq) {
                    state.lastSentSeq = seq;
                    sendRawLocked(state, json);
                }
            }
        } catch (Exception e) {
            log.debug("Failed to send replay ball: {}", e.getMessage());
        }
    }

    private void flushBufferAndGoLive(ClientState state) {
        synchronized (state) {
            state.pendingLive.sort(Comparator.comparingInt(m -> m.ballSeq == null ? Integer.MAX_VALUE : m.ballSeq));
            for (BufferedMessage msg : state.pendingLive) {
                if (msg.ballSeq != null) {
                    if (msg.ballSeq > state.lastSentSeq) {
                        state.lastSentSeq = msg.ballSeq;
                        sendRawLocked(state, msg.json);
                    }
                } else {
                    sendRawLocked(state, msg.json);
                }
            }
            state.pendingLive.clear();
            state.replaying = false;
        }
    }

    private void sendRaw(ClientState state, String json) {
        synchronized (state) {
            sendRawLocked(state, json);
        }
    }

    private void sendRawLocked(ClientState state, String json) {
        if (!state.session.isOpen()) return;
        try {
            state.session.sendMessage(new TextMessage(json));
        } catch (Exception e) {
            log.debug("WS send failed for session {}: {}", state.session.getId(), e.getMessage());
        }
    }

    private static final class ClientState {
        final WebSocketSession session;
        final String matchId;
        int lastSentSeq;
        boolean replaying = true;
        final List<BufferedMessage> pendingLive = new ArrayList<>();

        ClientState(WebSocketSession session, String matchId, int since) {
            this.session = session;
            this.matchId = matchId;
            this.lastSentSeq = since;
        }
    }

    private record BufferedMessage(String json, Integer ballSeq) {}
}
