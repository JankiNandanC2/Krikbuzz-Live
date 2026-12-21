package com.krikbuzz.service;

import com.krikbuzz.model.BallEvent;
import com.krikbuzz.model.CricketMatch;
import com.krikbuzz.repo.BallEventRepository;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
public class ScorecardService {

    private final BallEventRepository ballEventRepository;

    public ScorecardService(BallEventRepository ballEventRepository) {
        this.ballEventRepository = ballEventRepository;
    }

    public Map<String, Object> computeScorecard(CricketMatch match) {
        List<BallEvent> cycleBalls = ballEventRepository
                .findByMatchIdAndCycleOrderBySeqAsc(match.getId(), match.getCurrentCycle());
        return computeFromBalls(match, cycleBalls);
    }

    public Map<String, Object> computeFromBalls(CricketMatch match, List<BallEvent> cycleBalls) {
        List<BallEvent> inn1 = new ArrayList<>();
        List<BallEvent> inn2 = new ArrayList<>();
        for (BallEvent b : cycleBalls) {
            if (b.getInnings() == 1) inn1.add(b);
            else inn2.add(b);
        }

        Map<String, Object> inn1Stats = computeInningsStats(inn1, match.getTeamA(), match.getTeamAShort(), match.getOversPerInnings(), null);
        Integer target = match.getTargetRuns();
        if (target == null && match.getCurrentInnings() >= 2) {
            target = ((Number) inn1Stats.get("runs")).intValue() + 1;
        }
        Map<String, Object> inn2Stats = computeInningsStats(inn2, match.getTeamB(), match.getTeamBShort(), match.getOversPerInnings(), target);

        Map<String, Object> active = match.getCurrentInnings() == 1 ? inn1Stats : inn2Stats;
        int activeLegalBalls = ((Number) active.get("legalBalls")).intValue();
        int currentOverInProgress = (activeLegalBalls / 6) + 1;
        boolean matchComplete = "COMPLETED".equalsIgnoreCase(match.getStatus());

        // Next over open for prediction: strictly after the over currently being bowled
        int openPredictionOver = activeLegalBalls == 0 ? 1 : (activeLegalBalls / 6) + 2;
        if (openPredictionOver > match.getOversPerInnings()) {
            openPredictionOver = -1; // no more overs left in current innings
        }

        List<Map<String, Object>> recent = new ArrayList<>();
        int start = Math.max(0, cycleBalls.size() - 12);
        for (int i = start; i < cycleBalls.size(); i++) {
            recent.add(ballToDto(cycleBalls.get(i)));
        }

        String statusText = buildStatusText(match, inn1Stats, inn2Stats, target);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("matchId", match.getId());
        res.put("title", match.getTitle());
        res.put("venue", match.getVenue());
        res.put("teamA", match.getTeamA());
        res.put("teamAShort", match.getTeamAShort());
        res.put("teamB", match.getTeamB());
        res.put("teamBShort", match.getTeamBShort());
        res.put("status", match.getStatus());
        res.put("statusText", statusText);
        res.put("oversPerInnings", match.getOversPerInnings());
        res.put("cycle", match.getCurrentCycle());
        res.put("currentInnings", match.getCurrentInnings());
        res.put("currentOver", Math.min(currentOverInProgress, match.getOversPerInnings()));
        res.put("openPredictionOver", matchComplete ? -1 : openPredictionOver);
        res.put("target", target);
        res.put("lastSeq", match.getLastSeq());
        res.put("runs", active.get("runs"));
        res.put("wickets", active.get("wickets"));
        res.put("legalBalls", active.get("legalBalls"));
        res.put("overs", active.get("overs"));
        res.put("runRate", active.get("runRate"));
        res.put("requiredRunRate", active.get("requiredRunRate"));
        res.put("innings1", inn1Stats);
        res.put("innings2", inn2Stats);
        res.put("innings1Summary", match.getInnings1Summary());
        res.put("innings2Summary", match.getInnings2Summary());
        res.put("recentBalls", recent);
        res.put("updatedAt", match.getUpdatedAt() != null ? match.getUpdatedAt().toString() : null);
        return res;
    }

    public Map<String, Object> computeInningsStats(List<BallEvent> balls, String battingTeam, String battingShort,
                                                   int maxOvers, Integer target) {
        int runs = 0;
        int wickets = 0;
        int legalBalls = 0;
        int extras = 0;
        int fours = 0;
        int sixes = 0;

        Map<String, int[]> batters = new LinkedHashMap<>(); // [runs, balls, fours, sixes, out]
        Map<String, int[]> bowlers = new LinkedHashMap<>(); // [runsConceded, legalBalls, wickets]

        for (BallEvent b : balls) {
            runs += b.getTotalRuns();
            extras += b.getRunsExtras();
            if (b.isLegal()) legalBalls++;
            if (b.isWicket()) wickets++;
            if (b.getRunsBatter() == 4) fours++;
            if (b.getRunsBatter() == 6) sixes++;

            int[] bat = batters.computeIfAbsent(b.getBatter(), k -> new int[5]);
            bat[0] += b.getRunsBatter();
            if (b.isLegal() || "NB".equals(b.getExtraType())) bat[1]++;
            if (b.getRunsBatter() == 4) bat[2]++;
            if (b.getRunsBatter() == 6) bat[3]++;
            if (b.isWicket()) bat[4] = 1;

            int[] bowl = bowlers.computeIfAbsent(b.getBowler(), k -> new int[3]);
            // Byes and leg-byes are not charged to the bowler
            if (!"B".equals(b.getExtraType()) && !"LB".equals(b.getExtraType())) {
                bowl[0] += b.getTotalRuns();
            }
            if (b.isLegal()) bowl[1]++;
            if (b.isWicket() && !"RUN OUT".equalsIgnoreCase(b.getWicketType())) bowl[2]++;
        }

        double runRate = legalBalls == 0 ? 0.0 : round2((runs * 6.0) / legalBalls);
        Double reqRunRate = null;
        if (target != null) {
            int remainingRuns = Math.max(0, target - runs);
            int remainingBalls = Math.max(0, (maxOvers * 6) - legalBalls);
            if (remainingRuns == 0) {
                reqRunRate = 0.0;
            } else if (remainingBalls > 0) {
                reqRunRate = round2((remainingRuns * 6.0) / remainingBalls);
            }
        }

        List<Map<String, Object>> batterList = new ArrayList<>();
        for (var e : batters.entrySet()) {
            int[] st = e.getValue();
            double sr = st[1] == 0 ? 0.0 : round2((st[0] * 100.0) / st[1]);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", e.getKey());
            m.put("runs", st[0]);
            m.put("balls", st[1]);
            m.put("fours", st[2]);
            m.put("sixes", st[3]);
            m.put("out", st[4] == 1);
            m.put("strikeRate", sr);
            batterList.add(m);
        }

        List<Map<String, Object>> bowlerList = new ArrayList<>();
        for (var e : bowlers.entrySet()) {
            int[] st = e.getValue();
            double econ = st[1] == 0 ? 0.0 : round2((st[0] * 6.0) / st[1]);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", e.getKey());
            m.put("runs", st[0]);
            m.put("overs", formatOvers(st[1]));
            m.put("legalBalls", st[1]);
            m.put("wickets", st[2]);
            m.put("economy", econ);
            bowlerList.add(m);
        }

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("team", battingTeam);
        stats.put("teamShort", battingShort);
        stats.put("runs", runs);
        stats.put("wickets", wickets);
        stats.put("legalBalls", legalBalls);
        stats.put("overs", formatOvers(legalBalls));
        stats.put("runRate", runRate);
        stats.put("requiredRunRate", reqRunRate);
        stats.put("extras", extras);
        stats.put("fours", fours);
        stats.put("sixes", sixes);
        stats.put("batters", batterList);
        stats.put("bowlers", bowlerList);
        return stats;
    }

    public static String formatOvers(int legalBalls) {
        return (legalBalls / 6) + "." + (legalBalls % 6);
    }

    public static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    public Map<String, Object> ballToDto(BallEvent b) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "ball");
        m.put("id", b.getId());
        m.put("matchId", b.getMatchId());
        m.put("seq", b.getSeq());
        m.put("cycle", b.getCycle());
        m.put("innings", b.getInnings());
        m.put("over", b.getOverNum());
        m.put("ballInOver", b.getBallInOver());
        m.put("overLabel", b.getOverLabel());
        m.put("legal", b.isLegal());
        m.put("runs", b.getTotalRuns());
        m.put("runsBatter", b.getRunsBatter());
        m.put("runsExtras", b.getRunsExtras());
        m.put("extraType", b.getExtraType());
        m.put("wicket", b.isWicket());
        m.put("wicketType", b.getWicketType());
        m.put("badge", b.getShortBadge());
        m.put("batter", b.getBatter());
        m.put("bowler", b.getBowler());
        m.put("commentary", b.getCommentary());
        m.put("timestamp", b.getCreatedAt() != null ? b.getCreatedAt().toString() : null);
        return m;
    }

    private String buildStatusText(CricketMatch match, Map<String, Object> inn1, Map<String, Object> inn2, Integer target) {
        if (match.getCurrentInnings() == 1) {
            return match.getTeamAShort() + " batting · " + match.getOversPerInnings() + " overs match";
        }
        int inn2Runs = ((Number) inn2.get("runs")).intValue();
        int inn2Balls = ((Number) inn2.get("legalBalls")).intValue();
        int inn2Wkts = ((Number) inn2.get("wickets")).intValue();
        if (target == null) {
            target = ((Number) inn1.get("runs")).intValue() + 1;
        }
        int need = target - inn2Runs;
        int ballsLeft = Math.max(0, (match.getOversPerInnings() * 6) - inn2Balls);
        if (need <= 0) {
            return match.getTeamBShort() + " won by " + (10 - inn2Wkts) + " wickets!";
        }
        if (ballsLeft == 0 || inn2Wkts >= 10) {
            if (need == 1) return "Match tied!";
            return match.getTeamAShort() + " won by " + (need - 1) + " runs!";
        }
        return match.getTeamBShort() + " need " + need + " runs in " + ballsLeft + " balls";
    }
}
