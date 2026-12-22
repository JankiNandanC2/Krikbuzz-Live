package com.krikbuzz;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.*;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:krikbuzz_test;DB_CLOSE_DELAY=-1",
        "krikbuzz.simulator.enabled=false",
        "krikbuzz.redis.enabled=false"
})
class ContractIntegrationTests {

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate rest;

    @Autowired
    ObjectMapper mapper;

    @Autowired
    com.krikbuzz.repo.MatchRepository matchRepository;

    @Autowired
    com.krikbuzz.repo.BallEventRepository ballEventRepository;

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    @Test
    void fullRequiredContractPasses() throws Exception {
        // 1. Health
        ResponseEntity<JsonNode> health = rest.getForEntity(url("/api/health"), JsonNode.class);
        assertEquals(HttpStatus.OK, health.getStatusCode());
        assertEquals("ok", health.getBody().get("status").asText());
        assertNotNull(health.getBody().get("aiProvider"));
        assertNotNull(health.getBody().get("aiModel"));

        // 2. Signup fan & login admin
        ResponseEntity<JsonNode> signup = rest.postForEntity(
                url("/api/auth/signup"),
                Map.of("email", "testfan@example.com", "password", "Secret123", "name", "Test Fan"),
                JsonNode.class);
        assertEquals(HttpStatus.CREATED, signup.getStatusCode());
        String fanToken = signup.getBody().get("token").asText();
        assertEquals("fan", signup.getBody().get("user").get("role").asText());

        ResponseEntity<JsonNode> adminLogin = rest.postForEntity(
                url("/api/auth/login"),
                Map.of("email", "admin@krikbuzz.live", "password", "Admin@123"),
                JsonNode.class);
        assertEquals(HttpStatus.OK, adminLogin.getStatusCode());
        String adminToken = adminLogin.getBody().get("token").asText();
        assertEquals("admin", adminLogin.getBody().get("user").get("role").asText());

        // 3. Simulate is admin-only
        assertEquals(HttpStatus.UNAUTHORIZED,
                rest.postForEntity(url("/api/matches/demo/simulate"), Map.of(), JsonNode.class).getStatusCode());

        HttpHeaders fanHeaders = bearer(fanToken);
        assertEquals(HttpStatus.FORBIDDEN,
                rest.exchange(url("/api/matches/demo/simulate"), HttpMethod.POST, new HttpEntity<>(Map.of(), fanHeaders), JsonNode.class).getStatusCode());

        HttpHeaders adminHeaders = bearer(adminToken);
        ResponseEntity<JsonNode> simRes = rest.exchange(
                url("/api/matches/demo/simulate"), HttpMethod.POST, new HttpEntity<>(Map.of("runs", 4), adminHeaders), JsonNode.class);
        assertEquals(HttpStatus.OK, simRes.getStatusCode());

        // 4. Matches & balls replay
        ResponseEntity<JsonNode> matches = rest.getForEntity(url("/api/matches"), JsonNode.class);
        assertEquals(HttpStatus.OK, matches.getStatusCode());
        assertTrue(matches.getBody().get("matches").size() >= 1);

        ResponseEntity<JsonNode> balls = rest.getForEntity(url("/api/matches/demo/balls?since=1"), JsonNode.class);
        assertEquals(HttpStatus.OK, balls.getStatusCode());
        assertTrue(balls.getBody().get("balls").size() >= 2);
        int prevSeq = 1;
        for (JsonNode b : balls.getBody().get("balls")) {
            int seq = b.get("seq").asInt();
            assertTrue(seq > prevSeq);
            prevSeq = seq;
        }

        // 5. Predictions: open over accepted, duplicate rejected, locked over rejected
        ResponseEntity<JsonNode> predOk = rest.exchange(
                url("/api/matches/demo/predictions"), HttpMethod.POST,
                new HttpEntity<>(Map.of("innings", 1, "over", 2, "bucket", "6-10"), fanHeaders),
                JsonNode.class);
        assertEquals(HttpStatus.CREATED, predOk.getStatusCode());

        ResponseEntity<JsonNode> predDup = rest.exchange(
                url("/api/matches/demo/predictions"), HttpMethod.POST,
                new HttpEntity<>(Map.of("innings", 1, "over", 2, "bucket", "11+"), fanHeaders),
                JsonNode.class);
        assertEquals(HttpStatus.CONFLICT, predDup.getStatusCode());

        ResponseEntity<JsonNode> predLocked = rest.exchange(
                url("/api/matches/demo/predictions"), HttpMethod.POST,
                new HttpEntity<>(Map.of("innings", 1, "over", 1, "bucket", "0-5"), fanHeaders),
                JsonNode.class);
        assertEquals(HttpStatus.CONFLICT, predLocked.getStatusCode());

        // 6. Leaderboard
        assertEquals(HttpStatus.OK,
                rest.getForEntity(url("/api/matches/demo/leaderboard"), JsonNode.class).getStatusCode());

        // 7. Chat moderation (422) & rate limit (5 per 10s -> 429)
        ResponseEntity<JsonNode> abusive = rest.exchange(
                url("/api/matches/demo/chat"), HttpMethod.POST,
                new HttpEntity<>(Map.of("text", "you are an idiot"), fanHeaders),
                JsonNode.class);
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, abusive.getStatusCode());

        for (int i = 0; i < 4; i++) {
            ResponseEntity<JsonNode> okChat = rest.exchange(
                    url("/api/matches/demo/chat"), HttpMethod.POST,
                    new HttpEntity<>(Map.of("text", "Nice shot #" + i), fanHeaders),
                    JsonNode.class);
            assertEquals(HttpStatus.CREATED, okChat.getStatusCode());
        }
        ResponseEntity<JsonNode> limited = rest.exchange(
                url("/api/matches/demo/chat"), HttpMethod.POST,
                new HttpEntity<>(Map.of("text", "Too fast message"), fanHeaders),
                JsonNode.class);
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, limited.getStatusCode());

        // 8. Ask the match (grounded + refusal)
        ResponseEntity<JsonNode> askScore = rest.postForEntity(
                url("/api/matches/demo/ask"), Map.of("question", "What is the score?"), JsonNode.class);
        assertEquals(HttpStatus.OK, askScore.getStatusCode());
        assertFalse(askScore.getBody().get("answer").asText().isBlank());

        ResponseEntity<JsonNode> askRefusal = rest.postForEntity(
                url("/api/matches/demo/ask"), Map.of("question", "What is the weather tomorrow?"), JsonNode.class);
        assertEquals(HttpStatus.OK, askRefusal.getStatusCode());
        assertTrue(askRefusal.getBody().get("answer").asText().toLowerCase().contains("only answer using the live match data"));

        // 9. WebSocket replay ordering check
        List<Integer> receivedSeqs = new CopyOnWriteArrayList<>();
        StandardWebSocketClient wsClient = new StandardWebSocketClient();
        WebSocketSession session = wsClient.execute(new TextWebSocketHandler() {
            @Override
            protected void handleTextMessage(WebSocketSession s, TextMessage message) throws Exception {
                JsonNode node = mapper.readTree(message.getPayload());
                if ("ball".equals(node.path("type").asText())) {
                    receivedSeqs.add(node.get("seq").asInt());
                }
            }
        }, "ws://localhost:" + port + "/ws?matchId=demo&since=1").get(5, TimeUnit.SECONDS);

        Thread.sleep(600);
        session.close();

        assertTrue(receivedSeqs.size() >= 2, "Expected replayed balls after seq=1, got " + receivedSeqs);
        for (int i = 0; i < receivedSeqs.size(); i++) {
            assertTrue(receivedSeqs.get(i) > 1);
            if (i > 0) assertTrue(receivedSeqs.get(i) > receivedSeqs.get(i - 1));
        }

        // 10. Evaluation Realtime Test: 50 concurrent WS clients receive live ball within 1 second
        int clientCount = 50;
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(clientCount);
        List<WebSocketSession> clients = new ArrayList<>(clientCount);
        int currentSeq = prevSeq;

        for (int i = 0; i < clientCount; i++) {
            WebSocketSession ws = wsClient.execute(new TextWebSocketHandler() {
                @Override
                protected void handleTextMessage(WebSocketSession s, TextMessage message) throws Exception {
                    JsonNode node = mapper.readTree(message.getPayload());
                    if ("ball".equals(node.path("type").asText()) && node.get("seq").asInt() > currentSeq) {
                        latch.countDown();
                    }
                }
            }, "ws://localhost:" + port + "/ws?matchId=demo&since=" + currentSeq).get(5, TimeUnit.SECONDS);
            clients.add(ws);
        }

        long startMs = System.currentTimeMillis();
        ResponseEntity<JsonNode> liveSim = rest.exchange(
                url("/api/matches/demo/simulate"), HttpMethod.POST,
                new HttpEntity<>(Map.of("runs", 6), adminHeaders), JsonNode.class);
        assertEquals(HttpStatus.OK, liveSim.getStatusCode());

        boolean allReceived = latch.await(1000, TimeUnit.MILLISECONDS);
        long elapsedMs = System.currentTimeMillis() - startMs;

        for (WebSocketSession ws : clients) {
            try { ws.close(); } catch (Exception ignored) {}
        }
        assertTrue(allReceived, "All 50 WS clients must receive the live ball within 1s (remaining=" + latch.getCount() + ", elapsed=" + elapsedMs + "ms)");

        // 11. Concurrent /simulate calls must NEVER produce duplicate seq numbers
        int concurrentCalls = 8;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(concurrentCalls);
        List<java.util.concurrent.Future<Integer>> futures = new ArrayList<>();
        for (int i = 0; i < concurrentCalls; i++) {
            futures.add(pool.submit(() -> {
                ResponseEntity<JsonNode> r = rest.exchange(
                        url("/api/matches/demo/simulate"), HttpMethod.POST,
                        new HttpEntity<>(Map.of("runs", 1), adminHeaders), JsonNode.class);
                assertEquals(HttpStatus.OK, r.getStatusCode());
                return r.getBody().get("ball").get("seq").asInt();
            }));
        }
        Set<Integer> uniqueSeqs = new HashSet<>();
        for (var f : futures) {
            int s = f.get(10, TimeUnit.SECONDS);
            assertTrue(uniqueSeqs.add(s), "Duplicate seq produced under concurrency: " + s);
        }
        pool.shutdownNow();
        assertEquals(concurrentCalls, uniqueSeqs.size());

        // 12. /ask rate limit (10 per minute per IP) — we already made 2 /ask calls above
        HttpHeaders askIpHeaders = new HttpHeaders();
        askIpHeaders.setContentType(MediaType.APPLICATION_JSON);
        askIpHeaders.set("X-Forwarded-For", "203.0.113.42");
        for (int i = 0; i < 10; i++) {
            ResponseEntity<JsonNode> r = rest.exchange(
                    url("/api/matches/demo/ask"), HttpMethod.POST,
                    new HttpEntity<>(Map.of("question", "Who will win?"), askIpHeaders), JsonNode.class);
            assertEquals(HttpStatus.OK, r.getStatusCode());
        }
        ResponseEntity<JsonNode> askLimited = rest.exchange(
                url("/api/matches/demo/ask"), HttpMethod.POST,
                new HttpEntity<>(Map.of("question", "What is the score?"), askIpHeaders), JsonNode.class);
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, askLimited.getStatusCode());

        // 13. Large WS replay (1000+ balls): must NOT close client for being slow; receive ALL in order
        String bigMatchId = "big-replay";
        com.krikbuzz.model.CricketMatch bigMatch = matchRepository.save(
                new com.krikbuzz.model.CricketMatch(bigMatchId, "Replay Test", "India", "IND", "Australia", "AUS", "Test", 200, false));
        int totalBigBalls = 1050;
        List<com.krikbuzz.model.BallEvent> batch = new ArrayList<>(totalBigBalls);
        for (int seq = 1; seq <= totalBigBalls; seq++) {
            com.krikbuzz.model.BallEvent b = new com.krikbuzz.model.BallEvent();
            b.setMatchId(bigMatchId);
            b.setSeq(seq);
            b.setCycle(1);
            b.setInnings(1);
            b.setOverNum(((seq - 1) / 6) + 1);
            b.setBallInOver(((seq - 1) % 6) + 1);
            b.setLegal(true);
            b.setRunsBatter(seq % 2);
            b.setRunsExtras(0);
            b.setTotalRuns(seq % 2);
            b.setExtraType("NONE");
            b.setWicket(false);
            b.setBatter("Rohit Sharma");
            b.setBowler("Mitchell Starc");
            b.setCommentary("Ball " + seq);
            batch.add(b);
        }
        ballEventRepository.saveAll(batch);
        bigMatch.setLastSeq(totalBigBalls);
        matchRepository.save(bigMatch);

        List<Integer> bigSeqs = new CopyOnWriteArrayList<>();
        java.util.concurrent.CountDownLatch bigLatch = new java.util.concurrent.CountDownLatch(totalBigBalls);
        WebSocketSession bigWs = wsClient.execute(new TextWebSocketHandler() {
            @Override
            protected void handleTextMessage(WebSocketSession s, TextMessage message) throws Exception {
                JsonNode node = mapper.readTree(message.getPayload());
                if ("ball".equals(node.path("type").asText())) {
                    bigSeqs.add(node.get("seq").asInt());
                    bigLatch.countDown();
                }
            }
        }, "ws://localhost:" + port + "/ws?matchId=" + bigMatchId + "&since=0").get(10, TimeUnit.SECONDS);

        boolean gotAllBig = bigLatch.await(15, TimeUnit.SECONDS);
        bigWs.close();
        assertTrue(gotAllBig, "Expected all " + totalBigBalls + " replayed balls, got " + bigSeqs.size());
        assertEquals(totalBigBalls, bigSeqs.size());
        for (int i = 0; i < bigSeqs.size(); i++) {
            assertEquals(i + 1, bigSeqs.get(i), "Ball seq out of order at index " + i);
        }
    }

    private HttpHeaders bearer(String token) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(token);
        return h;
    }
}
