package com.krikbuzz.controller;

import com.krikbuzz.model.BallEvent;
import com.krikbuzz.model.CricketMatch;
import com.krikbuzz.repo.BallEventRepository;
import com.krikbuzz.repo.MatchRepository;
import com.krikbuzz.service.*;
import com.krikbuzz.ws.RealtimeHub;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping("/api/matches")
public class MatchController {

    private final MatchRepository matchRepository;
    private final BallEventRepository ballEventRepository;
    private final ScorecardService scorecardService;
    private final PredictionService predictionService;
    private final MatchSimulatorService simulatorService;
    private final AuthService authService;
    private final RealtimeHub realtimeHub;

    public MatchController(MatchRepository matchRepository,
                           BallEventRepository ballEventRepository,
                           ScorecardService scorecardService,
                           PredictionService predictionService,
                           MatchSimulatorService simulatorService,
                           AuthService authService,
                           RealtimeHub realtimeHub) {
        this.matchRepository = matchRepository;
        this.ballEventRepository = ballEventRepository;
        this.scorecardService = scorecardService;
        this.predictionService = predictionService;
        this.simulatorService = simulatorService;
        this.authService = authService;
        this.realtimeHub = realtimeHub;
    }

    @GetMapping
    public Map<String, Object> listMatches() {
        List<CricketMatch> matches = matchRepository.findAll();
        List<Map<String, Object>> list = new ArrayList<>();
        for (CricketMatch m : matches) {
            Map<String, Object> sc = scorecardService.computeScorecard(m);
            sc.put("wsClients", realtimeHub.getConnectedClientCount(m.getId()));
            list.add(sc);
        }
        return Map.of("matches", list);
    }

    @GetMapping("/{id}")
    public Map<String, Object> getMatch(@PathVariable String id) {
        CricketMatch match = matchRepository.findById(id)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "MATCH_NOT_FOUND", "Match not found"));
        Map<String, Object> sc = scorecardService.computeScorecard(match);
        sc.put("wsClients", realtimeHub.getConnectedClientCount(id));
        return sc;
    }

    @GetMapping("/{id}/balls")
    public Map<String, Object> getBalls(
            @PathVariable String id,
            @RequestParam(defaultValue = "0") int since) {
        if (!matchRepository.existsById(id)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "MATCH_NOT_FOUND", "Match not found");
        }
        List<BallEvent> balls = ballEventRepository
                .findByMatchIdAndSeqGreaterThanOrderBySeqAsc(id, Math.max(0, since));
        List<Map<String, Object>> dto = balls.stream().map(scorecardService::ballToDto).toList();
        return Map.of("balls", dto, "count", dto.size(), "since", since);
    }

    @PostMapping("/{id}/predictions")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> predict(
            @PathVariable String id,
            @RequestBody Map<String, Object> body,
            HttpServletRequest request) {
        JwtService.TokenClaims user = authService.requireUser(request);
        int innings = parseIntField(body, "innings", -1);
        int over = parseIntField(body, "over", -1);
        String bucket = body.get("bucket") == null ? "" : String.valueOf(body.get("bucket"));
        Map<String, Object> pred = predictionService.submitPrediction(id, user, innings, over, bucket);
        return Map.of("prediction", pred);
    }

    @GetMapping("/{id}/predictions/me")
    public Map<String, Object> myPredictions(@PathVariable String id, HttpServletRequest request) {
        JwtService.TokenClaims user = authService.requireUser(request);
        return Map.of("predictions", predictionService.getUserPredictions(id, user.userId()));
    }

    @GetMapping("/{id}/leaderboard")
    public Map<String, Object> leaderboard(@PathVariable String id) {
        if (!matchRepository.existsById(id)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "MATCH_NOT_FOUND", "Match not found");
        }
        return Map.of("leaderboard", predictionService.getLeaderboard(id));
    }

    @PostMapping("/{id}/simulate")
    public Map<String, Object> simulate(
            @PathVariable String id,
            @RequestBody(required = false) Map<String, Object> body,
            HttpServletRequest request) {
        authService.requireAdmin(request);
        return simulatorService.simulateNextBall(id, body);
    }

    private int parseIntField(Map<String, Object> body, String key, int fallback) {
        Object val = body.get(key);
        if (val instanceof Number n) return n.intValue();
        if (val instanceof String s) {
            try { return Integer.parseInt(s.trim()); } catch (NumberFormatException ignored) {}
        }
        return fallback;
    }
}
