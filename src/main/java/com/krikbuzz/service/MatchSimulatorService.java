package com.krikbuzz.service;

import com.krikbuzz.model.BallEvent;
import com.krikbuzz.model.CricketMatch;
import com.krikbuzz.repo.BallEventRepository;
import com.krikbuzz.repo.MatchRepository;
import com.krikbuzz.ws.RealtimeHub;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;

@Service
public class MatchSimulatorService {

    private static final Logger log = LoggerFactory.getLogger(MatchSimulatorService.class);

    private static final String[] TEAM_A_BATTERS = {
        "Rohit Sharma", "Yashasvi Jaiswal", "Virat Kohli", "Suryakumar Yadav",
        "Hardik Pandya", "Rishabh Pant", "Ravindra Jadeja", "Axar Patel",
        "Jasprit Bumrah", "Mohammed Siraj", "Arshdeep Singh"
    };
    private static final String[] TEAM_B_BATTERS = {
        "Travis Head", "David Warner", "Mitchell Marsh", "Glenn Maxwell",
        "Marcus Stoinis", "Tim David", "Matthew Wade", "Pat Cummins",
        "Mitchell Starc", "Adam Zampa", "Josh Hazlewood"
    };
    private static final String[] TEAM_A_BOWLERS = {
        "Jasprit Bumrah", "Arshdeep Singh", "Mohammed Siraj", "Hardik Pandya", "Ravindra Jadeja"
    };
    private static final String[] TEAM_B_BOWLERS = {
        "Mitchell Starc", "Pat Cummins", "Josh Hazlewood", "Adam Zampa", "Glenn Maxwell"
    };
    private static final String[] WICKET_TYPES = {"BOWLED", "CAUGHT", "LBW", "CAUGHT BEHIND", "RUN OUT"};

    private final MatchRepository matchRepository;
    private final BallEventRepository ballEventRepository;
    private final ScorecardService scorecardService;
    private final PredictionService predictionService;
    private final AiService aiService;
    private final RealtimeHub realtimeHub;
    private final boolean simulatorEnabled;

    // Cooldown ticks after a looped match ends before starting the next cycle
    private volatile int loopCooldownTicks = 0;

    public MatchSimulatorService(
            MatchRepository matchRepository,
            BallEventRepository ballEventRepository,
            ScorecardService scorecardService,
            PredictionService predictionService,
            AiService aiService,
            RealtimeHub realtimeHub,
            @Value("${krikbuzz.simulator.enabled:true}") boolean simulatorEnabled) {
        this.matchRepository = matchRepository;
        this.ballEventRepository = ballEventRepository;
        this.scorecardService = scorecardService;
        this.predictionService = predictionService;
        this.aiService = aiService;
        this.realtimeHub = realtimeHub;
        this.simulatorEnabled = simulatorEnabled;
    }

    @Scheduled(fixedDelayString = "${krikbuzz.simulator.interval-ms:2500}", initialDelay = 3000)
    public void tickDemoMatch() {
        if (!simulatorEnabled) return;
        try {
            if (loopCooldownTicks > 0) {
                loopCooldownTicks--;
                return;
            }
            CricketMatch match = matchRepository.findById("demo").orElse(null);
            if (match == null) return;
            simulateNextBall("demo", null);
        } catch (Exception e) {
            log.warn("Simulator tick failed: {}", e.getMessage());
        }
    }

    /**
     * Generates and persists the next ball for matchId, broadcasts it immediately (<1s),
     * scores predictions if an over completed, handles innings transition / auto-loop,
     * and fires non-blocking async AI commentary upgrade.
     */
    @Transactional
    public Map<String, Object> simulateNextBall(String matchId, Map<String, Object> override) {
        CricketMatch match = matchRepository.findById(matchId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "MATCH_NOT_FOUND", "Match not found"));

        // If match was completed and autoLoop is on, start a fresh cycle (keeping seq strictly monotonic!)
        if ("COMPLETED".equalsIgnoreCase(match.getStatus())) {
            if (!match.isAutoLoop() && override == null) {
                return scorecardService.computeScorecard(match);
            }
            match.setCurrentCycle(match.getCurrentCycle() + 1);
            match.setCurrentInnings(1);
            match.setTargetRuns(null);
            match.setInnings1Summary(null);
            match.setInnings2Summary(null);
            match.setStatus("LIVE");
        }

        int cycle = match.getCurrentCycle();
        int innings = match.getCurrentInnings();
        List<BallEvent> innBalls = ballEventRepository
                .findByMatchIdAndCycleAndInningsOrderBySeqAsc(matchId, cycle, innings);

        int legalBallsSoFar = 0;
        int runsSoFar = 0;
        int wicketsSoFar = 0;
        for (BallEvent b : innBalls) {
            if (b.isLegal()) legalBallsSoFar++;
            runsSoFar += b.getTotalRuns();
            if (b.isWicket()) wicketsSoFar++;
        }

        int overNum = (legalBallsSoFar / 6) + 1;
        int legalCountInOver = legalBallsSoFar % 6;

        String[] batters = innings == 1 ? TEAM_A_BATTERS : TEAM_B_BATTERS;
        String[] bowlers = innings == 1 ? TEAM_B_BOWLERS : TEAM_A_BOWLERS;
        int batterIdx = Math.min(wicketsSoFar, batters.length - 1);
        String batter = batters[batterIdx];
        String bowler = bowlers[(overNum - 1) % bowlers.length];

        BallEvent ball = new BallEvent();
        ball.setMatchId(matchId);
        int nextSeq = match.getLastSeq() + 1;
        ball.setSeq(nextSeq);
        ball.setCycle(cycle);
        ball.setInnings(innings);
        ball.setOverNum(overNum);
        ball.setBatter(batter);
        ball.setBowler(bowler);

        populateOutcome(ball, override, legalCountInOver);

        int newTeamRuns = runsSoFar + ball.getTotalRuns();
        int newTeamWickets = wicketsSoFar + (ball.isWicket() ? 1 : 0);

        // Instant deterministic line so live broadcast NEVER blocks on an external LLM call
        String instantCommentary = aiService.deterministicCommentary(ball, newTeamRuns, newTeamWickets);
        ball.setCommentary(instantCommentary);
        ball.setCreatedAt(Instant.now());

        ball = ballEventRepository.save(ball);
        match.setLastSeq(nextSeq);
        match.setUpdatedAt(Instant.now());

        // Check if this legal delivery finished the over
        boolean overFinished = ball.isLegal() && ball.getBallInOver() == 6;
        int scoredCount = 0;
        if (overFinished) {
            List<BallEvent> overBalls = new ArrayList<>();
            for (BallEvent b : innBalls) {
                if (b.getOverNum() == overNum) overBalls.add(b);
            }
            overBalls.add(ball);
            int overRuns = overBalls.stream().mapToInt(BallEvent::getTotalRuns).sum();
            scoredCount = predictionService.scoreOver(matchId, cycle, innings, overNum, overRuns);
        }

        // Check innings / match end
        int totalLegalAfter = legalBallsSoFar + (ball.isLegal() ? 1 : 0);
        boolean allOut = newTeamWickets >= 10;
        boolean oversDone = totalLegalAfter >= match.getOversPerInnings() * 6;
        boolean targetChased = innings == 2 && match.getTargetRuns() != null && newTeamRuns >= match.getTargetRuns();

        List<BallEvent> updatedInnBalls = new ArrayList<>(innBalls);
        updatedInnBalls.add(ball);
        String summaryEventText = null;
        int summaryInnings = 0;

        if (innings == 1 && (allOut || oversDone)) {
            Map<String, Object> inn1Stats = scorecardService.computeInningsStats(
                    updatedInnBalls, match.getTeamA(), match.getTeamAShort(), match.getOversPerInnings(), null);
            String summary = aiService.generateInningsSummary(match, 1, inn1Stats);
            match.setInnings1Summary(summary);
            match.setTargetRuns(newTeamRuns + 1);
            match.setCurrentInnings(2);
            summaryEventText = summary;
            summaryInnings = 1;
        } else if (innings == 2 && (allOut || oversDone || targetChased)) {
            Map<String, Object> inn2Stats = scorecardService.computeInningsStats(
                    updatedInnBalls, match.getTeamB(), match.getTeamBShort(), match.getOversPerInnings(), match.getTargetRuns());
            String summary = aiService.generateInningsSummary(match, 2, inn2Stats);
            match.setInnings2Summary(summary);
            match.setStatus("COMPLETED");
            summaryEventText = summary;
            summaryInnings = 2;
            if ("demo".equals(matchId) && match.isAutoLoop()) {
                loopCooldownTicks = 3; // brief pause so fans can read the result before looping
            }
        }

        matchRepository.save(match);

        // Broadcast ball immediately for sub-second WebSocket fan-out
        Map<String, Object> ballDto = scorecardService.ballToDto(ball);
        realtimeHub.broadcastEvent(matchId, ballDto);

        // Broadcast updated scorecard snapshot
        Map<String, Object> scorecard = scorecardService.computeScorecard(match);
        realtimeHub.broadcastEvent(matchId, Map.of("type", "scorecard", "data", scorecard));

        // Broadcast updated leaderboard if any predictions were scored
        if (scoredCount > 0) {
            realtimeHub.broadcastEvent(matchId, Map.of(
                    "type", "leaderboard",
                    "data", predictionService.getLeaderboard(matchId)
            ));
        }

        // Broadcast G2 AI innings summary
        if (summaryEventText != null) {
            Map<String, Object> sumPayload = new LinkedHashMap<>();
            sumPayload.put("type", "summary");
            sumPayload.put("innings", summaryInnings);
            sumPayload.put("summary", summaryEventText);
            realtimeHub.broadcastEvent(matchId, sumPayload);
        }

        // Async LLM commentary enrichment (NEVER blocks the live feed!)
        if (!"deterministic-grounded".equals(aiService.activeProvider())) {
            final Long ballDbId = ball.getId();
            final BallEvent ballSnapshot = ball;
            final int finalRuns = newTeamRuns;
            final int finalWkts = newTeamWickets;
            CompletableFuture.runAsync(() -> {
                try {
                    String enriched = aiService.generateCommentary(ballSnapshot, finalRuns, finalWkts);
                    if (enriched != null && !enriched.isBlank() && !enriched.equals(instantCommentary)) {
                        ballEventRepository.findById(ballDbId).ifPresent(b -> {
                            b.setCommentary(enriched);
                            ballEventRepository.save(b);
                            Map<String, Object> patch = new LinkedHashMap<>();
                            patch.put("type", "commentary");
                            patch.put("seq", b.getSeq());
                            patch.put("commentary", enriched);
                            realtimeHub.broadcastEvent(matchId, patch);
                        });
                    }
                } catch (Exception e) {
                    log.debug("Async commentary enrichment skipped: {}", e.getMessage());
                }
            });
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ball", ballDto);
        result.put("scorecard", scorecard);
        return result;
    }

    private void populateOutcome(BallEvent ball, Map<String, Object> override, int legalCountInOver) {
        if (override != null && !override.isEmpty()) {
            boolean wicket = Boolean.TRUE.equals(override.get("wicket"));
            String extraType = override.get("extraType") != null
                    ? String.valueOf(override.get("extraType")).toUpperCase(Locale.ROOT)
                    : "NONE";
            int runsBatter = override.get("runs") instanceof Number n ? n.intValue() : 0;
            int runsExtras = ("WD".equals(extraType) || "NB".equals(extraType)) ? 1 : 0;
            boolean legal = !("WD".equals(extraType) || "NB".equals(extraType));

            ball.setExtraType(extraType);
            ball.setLegal(legal);
            ball.setBallInOver(legal ? legalCountInOver + 1 : legalCountInOver);
            ball.setRunsBatter(wicket ? 0 : runsBatter);
            ball.setRunsExtras(runsExtras);
            ball.setTotalRuns(ball.getRunsBatter() + ball.getRunsExtras());
            ball.setWicket(wicket);
            ball.setWicketType(wicket ? "CAUGHT" : null);
            return;
        }

        // Realistic T20 delivery probability distribution
        int roll = ThreadLocalRandom.current().nextInt(100);
        if (roll < 24) {
            setLegalBall(ball, legalCountInOver, 0, false, null);
        } else if (roll < 52) {
            setLegalBall(ball, legalCountInOver, 1, false, null);
        } else if (roll < 64) {
            setLegalBall(ball, legalCountInOver, 2, false, null);
        } else if (roll < 66) {
            setLegalBall(ball, legalCountInOver, 3, false, null);
        } else if (roll < 80) {
            setLegalBall(ball, legalCountInOver, 4, false, null);
        } else if (roll < 88) {
            setLegalBall(ball, legalCountInOver, 6, false, null);
        } else if (roll < 93) {
            String wType = WICKET_TYPES[ThreadLocalRandom.current().nextInt(WICKET_TYPES.length)];
            setLegalBall(ball, legalCountInOver, 0, true, wType);
        } else if (roll < 97) {
            // Wide
            ball.setLegal(false);
            ball.setBallInOver(legalCountInOver);
            ball.setExtraType("WD");
            ball.setRunsBatter(0);
            ball.setRunsExtras(1);
            ball.setTotalRuns(1);
            ball.setWicket(false);
        } else {
            // No-ball
            int batRuns = ThreadLocalRandom.current().nextBoolean() ? 1 : 4;
            ball.setLegal(false);
            ball.setBallInOver(legalCountInOver);
            ball.setExtraType("NB");
            ball.setRunsBatter(batRuns);
            ball.setRunsExtras(1);
            ball.setTotalRuns(batRuns + 1);
            ball.setWicket(false);
        }
    }

    private void setLegalBall(BallEvent ball, int legalCountInOver, int runs, boolean wicket, String wicketType) {
        ball.setLegal(true);
        ball.setBallInOver(legalCountInOver + 1);
        ball.setExtraType("NONE");
        ball.setRunsBatter(runs);
        ball.setRunsExtras(0);
        ball.setTotalRuns(runs);
        ball.setWicket(wicket);
        ball.setWicketType(wicketType);
    }
}
