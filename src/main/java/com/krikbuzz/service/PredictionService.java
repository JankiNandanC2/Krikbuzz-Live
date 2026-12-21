package com.krikbuzz.service;

import com.krikbuzz.model.BallEvent;
import com.krikbuzz.model.CricketMatch;
import com.krikbuzz.model.Prediction;
import com.krikbuzz.repo.BallEventRepository;
import com.krikbuzz.repo.MatchRepository;
import com.krikbuzz.repo.PredictionRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@Service
public class PredictionService {

    private static final List<String> VALID_BUCKETS = List.of("0-5", "6-10", "11+");

    private final PredictionRepository predictionRepository;
    private final MatchRepository matchRepository;
    private final BallEventRepository ballEventRepository;

    public PredictionService(PredictionRepository predictionRepository,
                             MatchRepository matchRepository,
                             BallEventRepository ballEventRepository) {
        this.predictionRepository = predictionRepository;
        this.matchRepository = matchRepository;
        this.ballEventRepository = ballEventRepository;
    }

    @Transactional
    public Map<String, Object> submitPrediction(String matchId, JwtService.TokenClaims user,
                                                int innings, int over, String rawBucket) {
        CricketMatch match = matchRepository.findById(matchId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "MATCH_NOT_FOUND", "Match not found"));

        String bucket = rawBucket == null ? "" : rawBucket.trim();
        if (!VALID_BUCKETS.contains(bucket)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_BUCKET",
                    "Bucket must be one of: 0-5, 6-10, 11+");
        }
        if (innings < 1 || innings > 2) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_INNINGS", "Innings must be 1 or 2");
        }
        if (over < 1 || over > match.getOversPerInnings()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_OVER",
                    "Over must be between 1 and " + match.getOversPerInnings());
        }

        // Lock rule: prediction closes as soon as the over has started (any ball recorded in that over)
        if (innings < match.getCurrentInnings()) {
            throw new ApiException(HttpStatus.CONFLICT, "OVER_LOCKED",
                    "Predictions are locked: innings " + innings + " is already finished.");
        }
        if (innings == match.getCurrentInnings()) {
            List<BallEvent> existingBalls = ballEventRepository
                    .findByMatchIdAndCycleAndInningsAndOverNumOrderBySeqAsc(matchId, match.getCurrentCycle(), innings, over);
            if (!existingBalls.isEmpty()) {
                throw new ApiException(HttpStatus.CONFLICT, "OVER_LOCKED",
                        "Predictions are locked: over " + over + " has already started.");
            }
        }

        // Prevent duplicate prediction per fan per over
        Optional<Prediction> dup = predictionRepository
                .findByMatchIdAndCycleAndInningsAndOverNumAndUserId(
                        matchId, match.getCurrentCycle(), innings, over, user.userId());
        if (dup.isPresent()) {
            throw new ApiException(HttpStatus.CONFLICT, "DUPLICATE_PREDICTION",
                    "You already submitted a prediction for innings " + innings + ", over " + over + ".");
        }

        Prediction p = new Prediction();
        p.setMatchId(matchId);
        p.setCycle(match.getCurrentCycle());
        p.setInnings(innings);
        p.setOverNum(over);
        p.setUserId(user.userId());
        p.setUserName(user.name());
        p.setBucket(bucket);
        p = predictionRepository.save(p);

        return predictionToDto(p);
    }

    /**
     * Scores all unscored predictions for a completed over.
     * Scoring: 10 points for exact bucket, 3 points for adjacent bucket, 0 otherwise.
     */
    @Transactional
    public int scoreOver(String matchId, int cycle, int innings, int overNum, int actualRuns) {
        List<Prediction> pending = predictionRepository
                .findByMatchIdAndCycleAndInningsAndOverNumAndScoredFalse(matchId, cycle, innings, overNum);
        if (pending.isEmpty()) return 0;

        String actualBucket = bucketForRuns(actualRuns);
        for (Prediction p : pending) {
            int pts = computePoints(p.getBucket(), actualBucket);
            p.setActualRuns(actualRuns);
            p.setActualBucket(actualBucket);
            p.setPointsAwarded(pts);
            p.setScored(true);
        }
        predictionRepository.saveAll(pending);
        return pending.size();
    }

    public static String bucketForRuns(int runs) {
        if (runs <= 5) return "0-5";
        if (runs <= 10) return "6-10";
        return "11+";
    }

    public static int computePoints(String predicted, String actual) {
        int pi = VALID_BUCKETS.indexOf(predicted);
        int ai = VALID_BUCKETS.indexOf(actual);
        if (pi < 0 || ai < 0) return 0;
        int diff = Math.abs(pi - ai);
        if (diff == 0) return 10;
        if (diff == 1) return 3;
        return 0;
    }

    public List<Map<String, Object>> getLeaderboard(String matchId) {
        List<Prediction> all = predictionRepository.findByMatchId(matchId);
        Map<Long, LeaderboardAcc> byUser = new LinkedHashMap<>();
        for (Prediction p : all) {
            LeaderboardAcc acc = byUser.computeIfAbsent(p.getUserId(),
                    k -> new LeaderboardAcc(p.getUserId(), p.getUserName()));
            acc.totalPredictions++;
            if (p.isScored()) {
                acc.scored++;
                acc.points += p.getPointsAwarded();
                if (p.getPointsAwarded() == 10) acc.exact++;
                else if (p.getPointsAwarded() == 3) acc.adjacent++;
            }
        }
        List<LeaderboardAcc> sorted = new ArrayList<>(byUser.values());
        sorted.sort(Comparator.comparingInt((LeaderboardAcc a) -> -a.points)
                .thenComparingInt(a -> -a.exact)
                .thenComparingInt(a -> -a.adjacent)
                .thenComparing(a -> a.name));

        List<Map<String, Object>> result = new ArrayList<>();
        int rank = 1;
        for (LeaderboardAcc a : sorted) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("rank", rank++);
            row.put("userId", a.userId);
            row.put("name", a.name);
            row.put("points", a.points);
            row.put("exact", a.exact);
            row.put("adjacent", a.adjacent);
            row.put("totalPredictions", a.totalPredictions);
            row.put("scoredPredictions", a.scored);
            row.put("accuracy", a.scored == 0 ? 0 : Math.round((a.exact * 100.0) / a.scored));
            result.add(row);
        }
        return result;
    }

    public List<Map<String, Object>> getUserPredictions(String matchId, Long userId) {
        return predictionRepository.findByMatchIdAndUserIdOrderByCreatedAtDesc(matchId, userId)
                .stream()
                .map(this::predictionToDto)
                .toList();
    }

    private Map<String, Object> predictionToDto(Prediction p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", p.getId());
        m.put("matchId", p.getMatchId());
        m.put("cycle", p.getCycle());
        m.put("innings", p.getInnings());
        m.put("over", p.getOverNum());
        m.put("userId", p.getUserId());
        m.put("userName", p.getUserName());
        m.put("bucket", p.getBucket());
        m.put("scored", p.isScored());
        m.put("actualRuns", p.getActualRuns());
        m.put("actualBucket", p.getActualBucket());
        m.put("pointsAwarded", p.getPointsAwarded());
        m.put("createdAt", p.getCreatedAt().toString());
        return m;
    }

    private static final class LeaderboardAcc {
        final Long userId;
        final String name;
        int points;
        int exact;
        int adjacent;
        int scored;
        int totalPredictions;

        LeaderboardAcc(Long userId, String name) {
            this.userId = userId;
            this.name = name;
        }
    }
}
