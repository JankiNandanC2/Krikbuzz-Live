package com.krikbuzz;

import com.fasterxml.jackson.databind.ObjectMapper;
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

        BallEvent b1 = ball(1, 1, 1, true, 4, 0, "NONE", false, "Rohit Sharma", "Mitchell Starc");
        BallEvent b2 = ball(2, 1, 1, false, 0, 1, "WD", false, "Rohit Sharma", "Mitchell Starc"); // wide: not legal
        BallEvent b3 = ball(3, 1, 2, true, 6, 0, "NONE", false, "Rohit Sharma", "Mitchell Starc");
        BallEvent b4 = ball(4, 1, 3, true, 0, 0, "NONE", true, "Rohit Sharma", "Mitchell Starc");

        Map<String, Object> sc = svc.computeFromBalls(match, List.of(b1, b2, b3, b4));
        assertEquals(11, sc.get("runs"));
        assertEquals(1, sc.get("wickets"));
        assertEquals(3, sc.get("legalBalls"));
        assertEquals("0.3", sc.get("overs"));
        assertEquals(22.0, sc.get("runRate"));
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
            assertTrue(rl.allow(key), "Message " + (i + 1) + " should be allowed");
        }
        assertFalse(rl.allow(key), "6th message within 10s must be blocked");
    }

    @Test
    void aiModerationBlocksAbuseAndAllowsNormalChat() {
        AiService ai = new AiService(mapper, "", "gemini-2.0-flash", "", "", "", "", 2000);
        assertTrue(ai.moderateChat("What a six by Rohit! Go India!").allowed());
        assertFalse(ai.moderateChat("You are a stupid idiot").allowed());
    }

    @Test
    void askTheMatchIsGroundedAndRefusesOutOfScopeQuestions() {
        ScorecardService scSvc = new ScorecardService(null);
        AiService ai = new AiService(mapper, "", "gemini-2.0-flash", "", "", "", "", 2000);
        CricketMatch match = new CricketMatch("demo", "IND vs AUS", "India", "IND", "Australia", "AUS", "Wankhede", 5, true);
        BallEvent b1 = ball(1, 1, 1, true, 6, 0, "NONE", false, "Virat Kohli", "Pat Cummins");
        Map<String, Object> sc = scSvc.computeFromBalls(match, List.of(b1));

        String topAns = ai.deterministicAsk(match, sc, "Who is the top scorer?");
        assertTrue(topAns.contains("Virat Kohli"));
        assertTrue(topAns.contains("6 runs"));

        String refusal = ai.deterministicAsk(match, sc, "What is the weather forecast tomorrow?");
        assertTrue(refusal.toLowerCase().contains("only answer using the live match data"));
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

    private BallEvent ball(int seq, int over, int ballInOver, boolean legal, int runsBat,
                           int runsEx, String extraType, boolean wicket, String batter, String bowler) {
        BallEvent b = new BallEvent();
        b.setMatchId("demo");
        b.setSeq(seq);
        b.setCycle(1);
        b.setInnings(1);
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
