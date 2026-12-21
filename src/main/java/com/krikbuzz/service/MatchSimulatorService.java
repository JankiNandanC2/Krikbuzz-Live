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
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

@Service
public class MatchSimulatorService {

    private static final Logger log = LoggerFactory.getLogger(MatchSimulatorService.class);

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
    private final TransactionTemplate transactionTemplate;
    private final boolean simulatorEnabled;

    // Per-match mutex prevents concurrent simulator tick + /simulate from ever generating duplicate seq
    private final ConcurrentHashMap<String, Object> matchLocks = new ConcurrentHashMap<>();

    public MatchSimulatorService(
            MatchRepository matchRepository,
            BallEventRepository ballEventRepository,
            ScorecardService scorecardService,
            PredictionService predictionService,
            AiService aiService,
            RealtimeHub realtimeHub,
            TransactionTemplate transactionTemplate,
            @Value("${krikbuzz.simulator.enabled:true}") boolean simulatorEnabled) {
        this.matchRepository = matchRepository;
        this.ballEventRepository = ballEventRepository;
        this.scorecardService = scorecardService;
        this.predictionService = predictionService;
        this.aiService = aiService;
        this.realtimeHub = realtimeHub;
        this.transactionTemplate = transactionTemplate;
        this.simulatorEnabled = simulatorEnabled;
    }

    /**
     * Fires every 2.5s (always <= 3s, including innings breaks and loop transitions!).
     */
    @Scheduled(fixedDelayString = "${krikbuzz.simulator.interval-ms:2500}", initialDelay = 2000)
    public void tickDemoMatch() {
        if (!simulatorEnabled) return;
        try {
            if (!matchRepository.existsById("demo")) return;
            simulateNextBall("demo", null);
        } catch (Exception e) {
            log.warn("Simulator tick failed: {}", e.getMessage());
        }
    }

    /**
     * Thread-safe per-match ball simulation.
     *  - Serializes DB seq assignment under a per-match lock (no duplicate seq under concurrency).
     *  - Never blocks on LLM calls (instant deterministic commentary & innings summary).
     *  - Broadcasts WebSocket events strictly AFTER the DB transaction commits.
     */
    public Map<String, Object> simulateNextBall(String matchId, Map<String, Object> override) {
        Object lock = matchLocks.computeIfAbsent(matchId, k -> new Object());
        synchronized (lock) {
            return simulateNextBallLocked(matchId, override);
        }
    }

    private Map<String, Object> simulateNextBallLocked(String matchId, Map<String, Object> override) {
        List<Runnable> postCommitTasks = new ArrayList<>();

        Map<String, Object> result = transactionTemplate.execute(status -> {
            CricketMatch match = matchRepository.findById(matchId)
                    .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "MATCH_NOT_FOUND", "Match not found"));

            // Seamlessly start a fresh cycle immediately on loop (keeping seq strictly monotonic!)
            if ("COMPLETED".equalsIgnoreCase(match.getStatus())) {
                if (!match.isAutoLoop() && override == null) {
                    return Map.of("scorecard", scorecardService.computeScorecard(match));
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

            String[] battersLineup = innings == 1 ? ScorecardService.TEAM_A_BATTERS : ScorecardService.TEAM_B_BATTERS;
            String[] bowlers = innings == 1 ? TEAM_B_BOWLERS : TEAM_A_BOWLERS;
            String[] crease = ScorecardService.computeCurrentCrease(innBalls, battersLineup);
            String striker = crease[0];
            String bowler = bowlers[(overNum - 1) % bowlers.length];

            BallEvent ball = new BallEvent();
            ball.setMatchId(matchId);
            int nextSeq = match.getLastSeq() + 1;
            ball.setSeq(nextSeq);
            ball.setCycle(cycle);
            ball.setInnings(innings);
            ball.setOverNum(overNum);
            ball.setBatter(striker);
            ball.setBowler(bowler);

            populateOutcome(ball, override, legalCountInOver);

            int newTeamRuns = runsSoFar + ball.getTotalRuns();
            int newTeamWickets = wicketsSoFar + (ball.isWicket() ? 1 : 0);

            // Instant deterministic commentary so live feed NEVER waits on external LLM
            String instantCommentary = aiService.deterministicCommentary(ball, newTeamRuns, newTeamWickets);
            ball.setCommentary(instantCommentary);
            ball.setCreatedAt(Instant.now());

            ball = ballEventRepository.save(ball);
            match.setLastSeq(nextSeq);
            match.setUpdatedAt(Instant.now());

            boolean overFinished = ball.isLegal() && ball.getBallInOver() == 6;
            int scoredCount = 0;
            if (overFinished) {
                int overRuns = ball.getTotalRuns();
                for (BallEvent b : innBalls) {
                    if (b.getOverNum() == overNum) overRuns += b.getTotalRuns();
                }
                scoredCount = predictionService.scoreOver(matchId, cycle, innings, overNum, overRuns);
            }

            int totalLegalAfter = legalBallsSoFar + (ball.isLegal() ? 1 : 0);
            boolean allOut = newTeamWickets >= 10;
            boolean oversDone = totalLegalAfter >= match.getOversPerInnings() * 6;
            boolean targetChased = innings == 2 && match.getTargetRuns() != null && newTeamRuns >= match.getTargetRuns();

            List<BallEvent> updatedInnBalls = new ArrayList<>(innBalls);
            updatedInnBalls.add(ball);

            String summaryInstantText = null;
            int summaryInnings = 0;
            Map<String, Object> summaryInnStats = null;

            if (innings == 1 && (allOut || oversDone)) {
                summaryInnStats = scorecardService.computeInningsStats(
                        updatedInnBalls, match.getTeamA(), match.getTeamAShort(), match.getOversPerInnings(), null);
                summaryInstantText = aiService.deterministicInningsSummary(1, summaryInnStats);
                match.setInnings1Summary(summaryInstantText);
                match.setTargetRuns(newTeamRuns + 1);
                match.setCurrentInnings(2);
                summaryInnings = 1;
            } else if (innings == 2 && (allOut || oversDone || targetChased)) {
                summaryInnStats = scorecardService.computeInningsStats(
                        updatedInnBalls, match.getTeamB(), match.getTeamBShort(), match.getOversPerInnings(), match.getTargetRuns());
                summaryInstantText = aiService.deterministicInningsSummary(2, summaryInnStats);
                match.setInnings2Summary(summaryInstantText);
                match.setStatus("COMPLETED");
                summaryInnings = 2;
            }

            match = matchRepository.save(match);

            final Map<String, Object> ballDto = scorecardService.ballToDto(ball);
            final Map<String, Object> scorecard = scorecardService.computeScorecard(match);
            final int finalScoredCount = scoredCount;
            final String finalSummaryText = summaryInstantText;
            final int finalSummaryInnings = summaryInnings;
            final Map<String, Object> finalSummaryStats = summaryInnStats;
            final Long ballDbId = ball.getId();
            final BallEvent ballSnapshot = ball;
            final int finalRuns = newTeamRuns;
            final int finalWkts = newTeamWickets;
            final int finalCycle = cycle;
            final CricketMatch matchSnapshot = match;

            // Queue broadcasts strictly for AFTER DB commit
            postCommitTasks.add(() -> realtimeHub.broadcastEvent(matchId, ballDto));
            postCommitTasks.add(() -> realtimeHub.broadcastEvent(matchId, Map.of("type", "scorecard", "data", scorecard)));

            if (finalScoredCount > 0) {
                postCommitTasks.add(() -> realtimeHub.broadcastEvent(matchId, Map.of(
                        "type", "leaderboard",
                        "data", predictionService.getLeaderboard(matchId)
                )));
            }

            if (finalSummaryText != null) {
                Map<String, Object> sumPayload = new LinkedHashMap<>();
                sumPayload.put("type", "summary");
                sumPayload.put("innings", finalSummaryInnings);
                sumPayload.put("summary", finalSummaryText);
                postCommitTasks.add(() -> realtimeHub.broadcastEvent(matchId, sumPayload));

                // Async LLM innings summary enrichment (never blocks ball delivery!)
                if (!"deterministic-grounded".equals(aiService.activeProvider())) {
                    postCommitTasks.add(() -> CompletableFuture.runAsync(() -> {
                        try {
                            String enriched = aiService.generateInningsSummary(matchSnapshot, finalSummaryInnings, finalSummaryStats);
                            if (enriched != null && !enriched.isBlank() && !enriched.equals(finalSummaryText)) {
                                matchRepository.findById(matchId).ifPresent(m -> {
                                    if (m.getCurrentCycle() == finalCycle) {
                                        if (finalSummaryInnings == 1) m.setInnings1Summary(enriched);
                                        else m.setInnings2Summary(enriched);
                                        matchRepository.save(m);
                                    }
                                });
                                Map<String, Object> patch = new LinkedHashMap<>();
                                patch.put("type", "summary");
                                patch.put("innings", finalSummaryInnings);
                                patch.put("summary", enriched);
                                realtimeHub.broadcastEvent(matchId, patch);
                            }
                        } catch (Exception e) {
                            log.warn("Async innings summary enrichment failed: {}", e.getMessage());
                        }
                    }));
                }
            }

            // Async LLM commentary enrichment (rate-limited for free tier, never blocks live feed)
            if (!"deterministic-grounded".equals(aiService.activeProvider())) {
                postCommitTasks.add(() -> CompletableFuture.runAsync(() -> {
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
                        log.warn("Async commentary enrichment failed: {}", e.getMessage());
                    }
                }));
            }

            Map<String, Object> res = new LinkedHashMap<>();
            res.put("ball", ballDto);
            res.put("scorecard", scorecard);
            return res;
        });

        // Because transactionTemplate.execute() has now committed, every WS broadcast sees committed DB rows!
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    postCommitTasks.forEach(Runnable::run);
                }
            });
        } else {
            postCommitTasks.forEach(Runnable::run);
        }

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
            ball.setLegal(false);
            ball.setBallInOver(legalCountInOver);
            ball.setExtraType("WD");
            ball.setRunsBatter(0);
            ball.setRunsExtras(1);
            ball.setTotalRuns(1);
            ball.setWicket(false);
        } else {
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
