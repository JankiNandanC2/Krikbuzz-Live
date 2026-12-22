package com.krikbuzz;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.krikbuzz.config.StartupSecurityValidator;
import com.krikbuzz.model.BallEvent;
import com.krikbuzz.model.CricketMatch;
import com.krikbuzz.service.*;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class KrikbuzzCoreTests {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void scorecardCountsLegalBallsAndExtrasCorrectly() {
        ScorecardService svc = new ScorecardService(null);
        CricketMatch match = new CricketMatch("demo", "IND vs AUS", "India", "IND", "Australia", "AUS", "Wankhede", 5, true);

        BallEvent b1 = ball(1, 1, 1, 1, true, 4, 0, "NONE", false, "Rohit Sharma", "Mitchell Starc");
        BallEvent b2 = ball(2, 1, 1, 1, false, 0, 1, "WD", false, "Rohit Sharma", "Mitchell Starc");
        BallEvent b3 = ball(3, 1, 1, 2, true, 6, 0, "NONE", false, "Rohit Sharma", "Mitchell Starc");
        BallEvent b4 = ball(4, 1, 1, 3, true, 0, 0, "NONE", true, "Rohit Sharma", "Mitchell Starc");

        Map<String, Object> sc = svc.computeFromBalls(match, List.of(b1, b2, b3, b4));
        assertEquals(11, sc.get("runs"));
        assertEquals(1, sc.get("wickets"));
        assertEquals(3, sc.get("legalBalls"));
        assertEquals("0.3", sc.get("overs"));
        assertEquals(22.0, sc.get("runRate"));
    }

    @Test
    void statusTextUsesSingularBallAndRunGrammar() {
        ScorecardService svc = new ScorecardService(null);
        CricketMatch match = new CricketMatch("demo", "IND vs AUS", "India", "IND", "Australia", "AUS", "Wankhede", 1, true);
        match.setCurrentInnings(2);
        match.setTargetRuns(10);

        // 5 legal balls bowled in inn2, 8 runs scored -> need 2 runs in 1 ball
        List<BallEvent> balls = List.of(
                ball(1, 1, 1, 1, true, 4, 0, "NONE", false, "Rohit Sharma", "Mitchell Starc"),
                ball(2, 2, 1, 1, true, 2, 0, "NONE", false, "Travis Head", "Jasprit Bumrah"),
                ball(3, 2, 1, 2, true, 2, 0, "NONE", false, "Travis Head", "Jasprit Bumrah"),
                ball(4, 2, 1, 3, true, 2, 0, "NONE", false, "Travis Head", "Jasprit Bumrah"),
                ball(5, 2, 1, 4, true, 2, 0, "NONE", false, "Travis Head", "Jasprit Bumrah"),
                ball(6, 2, 1, 5, true, 0, 0, "NONE", false, "Travis Head", "Jasprit Bumrah")
        );
        Map<String, Object> sc = svc.computeFromBalls(match, balls);
        assertEquals("AUS need 2 runs in 1 ball", sc.get("statusText"));
    }

    @Test
    void strikeRotatesOnOddRunsEndOfOverAndWicket() {
        String[] lineup = ScorecardService.TEAM_A_BATTERS;
        // Start: Rohit (striker), Jaiswal (non-striker)
        BallEvent b1 = ball(1, 1, 1, 1, true, 1, 0, "NONE", false, "Rohit Sharma", "Mitchell Starc");
        String[] after1 = ScorecardService.computeCurrentCrease(List.of(b1), lineup);
        assertEquals("Yashasvi Jaiswal", after1[0]);
        assertEquals("Rohit Sharma", after1[1]);

        // End of over on a dot ball rotates strike back
        BallEvent b6 = ball(2, 1, 1, 6, true, 0, 0, "NONE", false, "Yashasvi Jaiswal", "Mitchell Starc");
        String[] afterOver = ScorecardService.computeCurrentCrease(List.of(b1, b6), lineup);
        assertEquals("Rohit Sharma", afterOver[0]);
        assertEquals("Yashasvi Jaiswal", afterOver[1]);

        // Wicket replaces striker with next batter (Virat Kohli)
        BallEvent b7 = ball(3, 1, 2, 1, true, 0, 0, "NONE", true, "Rohit Sharma", "Pat Cummins");
        String[] afterWkt = ScorecardService.computeCurrentCrease(List.of(b1, b6, b7), lineup);
        assertEquals("Virat Kohli", afterWkt[0]);
        assertEquals("Yashasvi Jaiswal", afterWkt[1]);
    }

    @Test
    void predictionBucketAndScoringWork() {
        assertEquals("0-5", PredictionService.bucketForRuns(0));
        assertEquals("0-5", PredictionService.bucketForRuns(5));
        assertEquals("6-10", PredictionService.bucketForRuns(6));
        assertEquals("6-10", PredictionService.bucketForRuns(10));
        assertEquals("11+", PredictionService.bucketForRuns(11));
        assertEquals("11+", PredictionService.bucketForRuns(22));

        assertEquals(10, PredictionService.computePoints("6-10", "6-10"));
        assertEquals(3, PredictionService.computePoints("0-5", "6-10"));
        assertEquals(3, PredictionService.computePoints("11+", "6-10"));
        assertEquals(0, PredictionService.computePoints("0-5", "11+"));
    }

    @Test
    void rateLimiterBlocksSixthMessageWithinTenSeconds() {
        RateLimitService rl = new RateLimitService();
        String key = "chat:demo:user1";
        for (int i = 0; i < 5; i++) {
            assertTrue(rl.allow(key));
        }
        assertFalse(rl.allow(key));
    }

    @Test
    void moderationBlocksAbuseWithoutBlockingNormalCricketWords() {
        AiService ai = new AiService(mapper, "", "gemini-3.6-flash", "", "", "", "", 2000, 10);
        // Must allow normal cricket chat containing "die", "mc", "bc", "MCG"
        assertTrue(ai.moderateChat("This pitch is going to die soon").allowed());
        assertTrue(ai.moderateChat("MCG looks packed and mc is great").allowed());
        assertTrue(ai.moderateChat("What a six by Rohit! bc").allowed());
        // Must still block abusive language
        assertFalse(ai.moderateChat("You are a stupid idiot").allowed());
    }

    @Test
    void askMatchesPlayerNameBeforeGenericScoreWord() {
        ScorecardService scSvc = new ScorecardService(null);
        AiService ai = new AiService(mapper, "", "gemini-3.6-flash", "", "", "", "", 2000, 10);
        CricketMatch match = new CricketMatch("demo", "IND vs AUS", "India", "IND", "Australia", "AUS", "Wankhede", 5, true);
        BallEvent b1 = ball(1, 1, 1, 1, true, 4, 0, "NONE", false, "Rohit Sharma", "Pat Cummins");
        BallEvent b2 = ball(2, 1, 1, 2, true, 6, 0, "NONE", false, "Virat Kohli", "Pat Cummins");
        Map<String, Object> sc = scSvc.computeFromBalls(match, List.of(b1, b2));

        String kohliAns = ai.deterministicAsk(match, sc, "What did Kohli score?");
        assertTrue(kohliAns.contains("Virat Kohli"), "Expected Kohli stats, got: " + kohliAns);
        assertTrue(kohliAns.contains("6 runs"));

        String refusal = ai.deterministicAsk(match, sc, "What is the weather forecast tomorrow?");
        assertTrue(refusal.toLowerCase().contains("only answer using the live match data"));
    }

    @Test
    void commentaryLlmCallRateLimitWorks() {
        AiService ai = new AiService(mapper, "", "gemini-3.6-flash", "", "", "", "", 2000, 2);
        assertTrue(ai.allowCommentaryLlmCall());
        assertTrue(ai.allowCommentaryLlmCall());
        assertFalse(ai.allowCommentaryLlmCall(), "3rd commentary LLM call within 60s must be throttled");
    }

    @Test
    void askRefusesOutOfScopeBeforeCallingLlmAndRateLimitsPerIp() {
        // Fake non-empty Gemini key that would throw/fail if actually called over the network
        AiService ai = new AiService(mapper, "fake-key-must-not-be-called", "gemini-3.6-flash", "", "", "", "", 1000, 10);
        CricketMatch match = new CricketMatch("demo", "IND vs AUS", "India", "IND", "Australia", "AUS", "Wankhede", 5, true);
        String ans = ai.askTheMatch(match, Map.of(), "Who will win this match?");
        assertEquals(AiService.OUT_OF_SCOPE_REFUSAL, ans);
        assertEquals("gemini", ai.activeProvider());
        assertEquals("gemini-3.6-flash", ai.activeModel());

        RateLimitService rl = new RateLimitService();
        for (int i = 0; i < 10; i++) {
            assertTrue(rl.allow("ask:127.0.0.1", 10, 60_000L));
        }
        assertFalse(rl.allow("ask:127.0.0.1", 10, 60_000L), "11th /ask request within 60s must be blocked");
    }

    @Test
    void productionSecurityValidatorFailsOnDefaults() {
        // Non-prod allows dev defaults
        assertDoesNotThrow(() -> StartupSecurityValidator.validate(false,
                StartupSecurityValidator.DEV_JWT_DEFAULT, StartupSecurityValidator.DEV_ADMIN_DEFAULT));

        // Prod rejects default JWT_SECRET
        assertThrows(IllegalStateException.class, () -> StartupSecurityValidator.validate(true,
                StartupSecurityValidator.DEV_JWT_DEFAULT, "StrongAdminPass!99"));

        // Prod rejects short JWT_SECRET
        assertThrows(IllegalStateException.class, () -> StartupSecurityValidator.validate(true,
                "too-short", "StrongAdminPass!99"));

        // Prod rejects default ADMIN_PASSWORD
        assertThrows(IllegalStateException.class, () -> StartupSecurityValidator.validate(true,
                "a-very-strong-unique-production-secret-key-1234567890",
                StartupSecurityValidator.DEV_ADMIN_DEFAULT));

        // Prod passes with strong unique secrets
        assertDoesNotThrow(() -> StartupSecurityValidator.validate(true,
                "a-very-strong-unique-production-secret-key-1234567890", "StrongAdminPass!99"));
    }

    @Test
    void jwtRoundTripAndTamperDetection() {
        JwtService jwt = new JwtService("test-secret-key-for-unit-tests-1234567890", 60_000, mapper);
        String token = jwt.createToken(42L, "fan@krikbuzz.live", "Priya", "fan");
        var parsed = jwt.parseAndVerify(token);
        assertTrue(parsed.isPresent());
        assertEquals(42L, parsed.get().userId());
        assertEquals("fan", parsed.get().role());
        assertFalse(parsed.get().isAdmin());
        assertTrue(jwt.parseAndVerify(token + "tamper").isEmpty());
    }

    private BallEvent ball(int seq, int innings, int over, int ballInOver, boolean legal, int runsBat,
                           int runsEx, String extraType, boolean wicket, String batter, String bowler) {
        BallEvent b = new BallEvent();
        b.setMatchId("demo");
        b.setSeq(seq);
        b.setCycle(1);
        b.setInnings(innings);
        b.setOverNum(over);
        b.setBallInOver(ballInOver);
        b.setLegal(legal);
        b.setRunsBatter(runsBat);
        b.setRunsExtras(runsEx);
        b.setTotalRuns(runsBat + runsEx);
        b.setExtraType(extraType);
        b.setWicket(wicket);
        b.setWicketType(wicket ? "BOWLED" : null);
        b.setBatter(batter);
        b.setBowler(bowler);
        b.setCommentary("test");
        return b;
    }
}
