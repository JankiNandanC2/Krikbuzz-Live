package com.krikbuzz.controller;

import com.krikbuzz.model.ChatMessage;
import com.krikbuzz.model.CricketMatch;
import com.krikbuzz.repo.ChatMessageRepository;
import com.krikbuzz.repo.MatchRepository;
import com.krikbuzz.service.*;
import com.krikbuzz.ws.RealtimeHub;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping("/api/matches/{id}")
public class ChatAndAskController {

    private final MatchRepository matchRepository;
    private final ChatMessageRepository chatMessageRepository;
    private final ScorecardService scorecardService;
    private final AiService aiService;
    private final RateLimitService rateLimitService;
    private final AuthService authService;
    private final RealtimeHub realtimeHub;

    public ChatAndAskController(MatchRepository matchRepository,
                                ChatMessageRepository chatMessageRepository,
                                ScorecardService scorecardService,
                                AiService aiService,
                                RateLimitService rateLimitService,
                                AuthService authService,
                                RealtimeHub realtimeHub) {
        this.matchRepository = matchRepository;
        this.chatMessageRepository = chatMessageRepository;
        this.scorecardService = scorecardService;
        this.aiService = aiService;
        this.rateLimitService = rateLimitService;
        this.authService = authService;
        this.realtimeHub = realtimeHub;
    }

    @GetMapping("/chat")
    public Map<String, Object> getChat(@PathVariable String id) {
        if (!matchRepository.existsById(id)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "MATCH_NOT_FOUND", "Match not found");
        }
        List<ChatMessage> recent = chatMessageRepository.findTop50ByMatchIdOrderByCreatedAtDesc(id);
        List<ChatMessage> chronological = new ArrayList<>(recent);
        Collections.reverse(chronological);
        return Map.of("messages", chronological.stream().map(this::chatToDto).toList());
    }

    @PostMapping("/chat")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> postChat(
            @PathVariable String id,
            @RequestBody Map<String, String> body,
            HttpServletRequest request) {
        if (!matchRepository.existsById(id)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "MATCH_NOT_FOUND", "Match not found");
        }
        JwtService.TokenClaims user = authService.requireUser(request);

        String text = body.getOrDefault("text", "").trim();
        if (text.isEmpty() || text.length() > 400) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_MESSAGE",
                    "Message text must be between 1 and 400 characters.");
        }

        // Rate limit: 5 messages per 10 seconds per user
        String rateKey = "chat:" + id + ":" + user.userId();
        if (!rateLimitService.allow(rateKey)) {
            int retry = rateLimitService.retryAfterSeconds(rateKey);
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED",
                    "Too many messages. Please wait " + retry + "s (limit: 5 messages per 10 seconds).");
        }

        // AI moderation: block abuse with HTTP 422
        AiService.ModerationResult mod = aiService.moderateChat(text);
        if (!mod.allowed()) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "MODERATION_BLOCKED", mod.reason());
        }

        ChatMessage saved = chatMessageRepository.save(
                new ChatMessage(id, user.userId(), user.name(), user.role(), text));
        Map<String, Object> dto = chatToDto(saved);
        realtimeHub.broadcastEvent(id, dto);
        return Map.of("message", dto);
    }

    @PostMapping("/ask")
    public Map<String, Object> ask(
            @PathVariable String id,
            @RequestBody Map<String, String> body,
            HttpServletRequest request) {
        CricketMatch match = matchRepository.findById(id)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "MATCH_NOT_FOUND", "Match not found"));

        // Rate limit /ask to 10 requests per minute per client IP
        String clientIp = extractClientIp(request);
        String rateKey = "ask:" + clientIp;
        if (!rateLimitService.allow(rateKey, 10, 60_000L)) {
            int retry = rateLimitService.retryAfterSeconds(rateKey, 60_000L);
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED",
                    "Too many questions. Please wait " + retry + "s (limit: 10 questions per minute).");
        }

        String question = body.getOrDefault("question", "").trim();
        if (question.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_QUESTION", "Question is required");
        }
        Map<String, Object> scorecard = scorecardService.computeScorecard(match);
        String answer = aiService.askTheMatch(match, scorecard, question);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("answer", answer);
        res.put("provider", aiService.activeProvider());
        res.put("groundedAtSeq", match.getLastSeq());
        return res;
    }

    private String extractClientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        String ip = request.getRemoteAddr();
        return ip == null ? "unknown" : ip;
    }

    private Map<String, Object> chatToDto(ChatMessage m) {
        Map<String, Object> dto = new LinkedHashMap<>();
        dto.put("type", "chat");
        dto.put("id", m.getId());
        dto.put("matchId", m.getMatchId());
        dto.put("userId", m.getUserId());
        dto.put("userName", m.getUserName());
        dto.put("userRole", m.getUserRole());
        dto.put("text", m.getText());
        dto.put("timestamp", m.getCreatedAt().toString());
        return dto;
    }
}
