package com.krikbuzz.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.krikbuzz.model.BallEvent;
import com.krikbuzz.model.CricketMatch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.regex.Pattern;

/**
 * Grounded AI Service for:
 *  - Ball-by-ball commentary (strictly from ball JSON only, rate-limited for free tier)
 *  - "Ask the match" Q&A (strictly from stored scorecard facts, player-name match before generic words)
 *  - Chat moderation (blocks abusive content without false-positive blocking normal cricket words)
 *  - Innings summary with 3 highlights (G2)
 */
@Service
public class AiService {

    private static final Logger log = LoggerFactory.getLogger(AiService.class);

    // Avoid false positives on normal cricket chat ("die", "mc", "bc", "MCG", "pitch dying", etc.)
    private static final Pattern ABUSIVE_PATTERN = Pattern.compile(
            "\\b(idiot|stupid|moron|loser|shut\\s*up|hate\\s+you|kill\\s+yourself|bastard|asshole|bitch|fuck|fucking|shit|dick|slut|whore|chutiya|madarchod|behenchod|bhosdike|gandu|harami|scam|spam\\s*link|free\\s*crypto)\\b",
            Pattern.CASE_INSENSITIVE
    );

    private final ObjectMapper mapper;
    private final HttpClient httpClient;
    private final String geminiKey;
    private final String geminiModel;
    private final String groqKey;
    private final String groqModel;
    private final String openRouterKey;
    private final String openRouterModel;
    private final Duration timeout;
    private final int maxCommentaryPerMinute;
    private final Deque<Long> commentaryCallTimes = new ConcurrentLinkedDeque<>();

    public AiService(
            ObjectMapper mapper,
            @Value("${krikbuzz.ai.gemini-api-key:}") String geminiKey,
            @Value("${krikbuzz.ai.gemini-model:gemini-3.6-flash}") String geminiModel,
            @Value("${krikbuzz.ai.groq-api-key:}") String groqKey,
            @Value("${krikbuzz.ai.groq-model:openai/gpt-oss-120b}") String groqModel,
            @Value("${krikbuzz.ai.openrouter-api-key:}") String openRouterKey,
            @Value("${krikbuzz.ai.openrouter-model:meta-llama/llama-3.1-8b-instruct:free}") String openRouterModel,
            @Value("${krikbuzz.ai.timeout-ms:4500}") long timeoutMs,
            @Value("${krikbuzz.ai.commentary-max-per-minute:10}") int maxCommentaryPerMinute) {
        this.mapper = mapper;
        this.geminiKey = trim(geminiKey);
        this.geminiModel = geminiModel;
        this.groqKey = trim(groqKey);
        this.groqModel = groqModel;
        this.openRouterKey = trim(openRouterKey);
        this.openRouterModel = openRouterModel;
        this.timeout = Duration.ofMillis(Math.max(1000, timeoutMs));
        this.maxCommentaryPerMinute = Math.max(1, maxCommentaryPerMinute);
        this.httpClient = HttpClient.newBuilder().connectTimeout(this.timeout).build();
    }

    public static final String OUT_OF_SCOPE_REFUSAL =
            "I can only answer using the live match data available here, and that information isn't in the stored match feed.";

    public String activeProvider() {
        if (!geminiKey.isEmpty()) return "gemini";
        if (!groqKey.isEmpty()) return "groq";
        if (!openRouterKey.isEmpty()) return "openrouter";
        return "deterministic-grounded";
    }

    public String activeModel() {
        if (!geminiKey.isEmpty()) return geminiModel;
        if (!groqKey.isEmpty()) return groqModel;
        if (!openRouterKey.isEmpty()) return openRouterModel;
        return "deterministic-fallback";
    }

    @PostConstruct
    public void logAiConfig() {
        log.info("Krikbuzz AI configured: provider={}, model={}, commentaryMaxPerMin={}",
                activeProvider(), activeModel(), maxCommentaryPerMinute);
    }

    public static boolean isOutOfScope(String question) {
        String ql = question == null ? "" : question.toLowerCase(Locale.ROOT);
        return ql.contains("weather") || ql.contains("rain") || ql.contains("toss") || ql.contains("umpire")
                || ql.contains("career") || ql.contains("world cup") || ql.contains("who will win")
                || ql.contains("predict") || ql.contains("pitch") || ql.contains("stadium capacity")
                || ql.contains("president") || ql.contains("stock") || ql.contains("recipe");
    }

    public boolean allowCommentaryLlmCall() {
        long now = System.currentTimeMillis();
        long cutoff = now - 60_000L;
        synchronized (commentaryCallTimes) {
            while (!commentaryCallTimes.isEmpty() && commentaryCallTimes.peekFirst() < cutoff) {
                commentaryCallTimes.pollFirst();
            }
            if (commentaryCallTimes.size() >= maxCommentaryPerMinute) {
                return false;
            }
            commentaryCallTimes.addLast(now);
            return true;
        }
    }

    /**
     * Generates a single crisp line of commentary grounded strictly in the ball event data.
     * Rate-limited to protect free-tier LLM quotas.
     */
    public String generateCommentary(BallEvent ball, int teamRuns, int teamWickets) {
        if (hasLlm() && allowCommentaryLlmCall()) {
            try {
                String system = "You are a live cricket commentator. Write EXACTLY one energetic sentence (max 22 words). " +
                        "Use ONLY the facts provided in the JSON. Never invent player history, speeds, distances, or stats not in the JSON.";
                String user = "Ball data: " + String.format(
                        "{\"over\":\"%s\",\"batter\":\"%s\",\"bowler\":\"%s\",\"runsBatter\":%d,\"extras\":%d,\"extraType\":\"%s\",\"wicket\":%s,\"wicketType\":\"%s\",\"score\":\"%d/%d\"}",
                        ball.getOverLabel(), ball.getBatter(), ball.getBowler(),
                        ball.getRunsBatter(), ball.getRunsExtras(), ball.getExtraType(),
                        ball.isWicket(), ball.getWicketType() == null ? "" : ball.getWicketType(),
                        teamRuns, teamWickets
                );
                String reply = callLlm(system, user);
                if (reply != null && !reply.isBlank()) {
                    return singleLine(reply, 240);
                }
                log.warn("LLM commentary returned empty reply (provider={})", activeProvider());
            } catch (Exception e) {
                log.warn("LLM commentary failed (provider={}), using grounded fallback: {}", activeProvider(), e.getMessage());
            }
        }
        return deterministicCommentary(ball, teamRuns, teamWickets);
    }

    public String deterministicCommentary(BallEvent ball, int teamRuns, int teamWickets) {
        String over = ball.getOverLabel();
        if (ball.isWicket()) {
            String type = ball.getWicketType() != null ? ball.getWicketType() : "OUT";
            return String.format("%s — WICKET! %s removes %s (%s). Score moves to %d/%d.",
                    over, ball.getBowler(), ball.getBatter(), type, teamRuns, teamWickets);
        }
        if ("WD".equals(ball.getExtraType())) {
            return String.format("%s — Wide ball from %s, %d extra run%s added. %d/%d.",
                    over, ball.getBowler(), ball.getTotalRuns(), ball.getTotalRuns() == 1 ? "" : "s", teamRuns, teamWickets);
        }
        if ("NB".equals(ball.getExtraType())) {
            return String.format("%s — No-ball by %s! %d run%s off the delivery, free hit next. %d/%d.",
                    over, ball.getBowler(), ball.getTotalRuns(), ball.getTotalRuns() == 1 ? "" : "s", teamRuns, teamWickets);
        }
        return switch (ball.getRunsBatter()) {
            case 6 -> String.format("%s — SIX! %s sends %s over the ropes! Total %d/%d.",
                    over, ball.getBatter(), ball.getBowler(), teamRuns, teamWickets);
            case 4 -> String.format("%s — FOUR! Crisp boundary by %s off %s. Total %d/%d.",
                    over, ball.getBatter(), ball.getBowler(), teamRuns, teamWickets);
            case 3 -> String.format("%s — Well run three by %s off %s. Score %d/%d.",
                    over, ball.getBatter(), ball.getBowler(), teamRuns, teamWickets);
            case 2 -> String.format("%s — %s works %s for a comfortable brace. %d/%d.",
                    over, ball.getBatter(), ball.getBowler(), teamRuns, teamWickets);
            case 1 -> String.format("%s — Single taken by %s off %s to keep the strike rotating. %d/%d.",
                    over, ball.getBatter(), ball.getBowler(), teamRuns, teamWickets);
            default -> String.format("%s — Dot ball! Tight delivery from %s to %s. %d/%d.",
                    over, ball.getBowler(), ball.getBatter(), teamRuns, teamWickets);
        };
    }

    /**
     * Strictly grounded Q&A from computed match scorecard snapshot.
     */
    public String askTheMatch(CricketMatch match, Map<String, Object> scorecard, String question) {
        if (question == null || question.isBlank()) {
            return "Please ask a question about the current match (for example: 'What is the score?' or 'Who is the top scorer?').";
        }
        String q = question.trim();

        // Run out-of-scope refusal check BEFORE calling the AI (saves latency & quota!)
        if (isOutOfScope(q)) {
            return OUT_OF_SCOPE_REFUSAL;
        }

        if (hasLlm()) {
            try {
                String factsJson = mapper.writeValueAsString(scorecard);
                String system = "You are Krikbuzz Live's grounded cricket analyst. Answer the user's question using ONLY the provided match JSON data. " +
                        "Rules:\n" +
                        "1. NEVER invent, guess, or estimate any number, stat, player, or event not explicitly present in the JSON.\n" +
                        "2. If the question asks about something NOT in the match data (e.g., weather, toss, career stats, future predictions, unrelated topics, umpires, pitch report), politely refuse by saying: \"I can only answer using the live match data available here, and that information isn't in the stored match feed.\"\n" +
                        "3. Keep the answer concise (1-3 sentences) and cite exact numbers from the JSON.\n" +
                        "4. Plain text only — do not output JSON path citations, markdown, or 【...】 tags.";
                String user = "MATCH_DATA_JSON:\n" + factsJson + "\n\nQUESTION: " + q;
                String reply = callLlm(system, user);
                if (reply != null && !reply.isBlank()) {
                    return reply.replaceAll("【[^】]*】", "").trim();
                }
                log.warn("LLM ask returned empty reply (provider={})", activeProvider());
            } catch (Exception e) {
                log.warn("LLM ask failed (provider={}), using grounded fallback: {}", activeProvider(), e.getMessage());
            }
        }
        return deterministicAsk(match, scorecard, q);
    }

    @SuppressWarnings("unchecked")
    public String deterministicAsk(CricketMatch match, Map<String, Object> scorecard, String question) {
        String ql = question.toLowerCase(Locale.ROOT);
        Map<String, Object> inn1 = (Map<String, Object>) scorecard.get("innings1");
        Map<String, Object> inn2 = (Map<String, Object>) scorecard.get("innings2");
        Map<String, Object> active = match.getCurrentInnings() == 1 ? inn1 : inn2;

        List<Map<String, Object>> allBatters = new ArrayList<>();
        allBatters.addAll((List<Map<String, Object>>) inn1.getOrDefault("batters", List.of()));
        allBatters.addAll((List<Map<String, Object>>) inn2.getOrDefault("batters", List.of()));

        List<Map<String, Object>> allBowlers = new ArrayList<>();
        allBowlers.addAll((List<Map<String, Object>>) inn1.getOrDefault("bowlers", List.of()));
        allBowlers.addAll((List<Map<String, Object>>) inn2.getOrDefault("bowlers", List.of()));

        // Refuse out-of-scope questions first
        if (isOutOfScope(ql)) {
            return OUT_OF_SCOPE_REFUSAL;
        }

        // Check player-specific names BEFORE generic keywords like "score" (e.g., "What did Kohli score?")
        for (Map<String, Object> b : allBatters) {
            String name = String.valueOf(b.get("name"));
            String last = name.contains(" ") ? name.substring(name.lastIndexOf(' ') + 1) : name;
            if (containsWord(ql, name.toLowerCase(Locale.ROOT)) || containsWord(ql, last.toLowerCase(Locale.ROOT))) {
                return String.format("%s has scored %d runs off %d ball%s (%d fours, %d sixes, SR %s)%s.",
                        name, ((Number) b.get("runs")).intValue(),
                        ((Number) b.get("balls")).intValue(),
                        ((Number) b.get("balls")).intValue() == 1 ? "" : "s",
                        ((Number) b.get("fours")).intValue(), ((Number) b.get("sixes")).intValue(),
                        b.get("strikeRate"), Boolean.TRUE.equals(b.get("out")) ? " [out]" : " [not out]");
            }
        }
        for (Map<String, Object> bw : allBowlers) {
            String name = String.valueOf(bw.get("name"));
            String last = name.contains(" ") ? name.substring(name.lastIndexOf(' ') + 1) : name;
            if (containsWord(ql, name.toLowerCase(Locale.ROOT)) || containsWord(ql, last.toLowerCase(Locale.ROOT))) {
                return String.format("%s has bowling figures of %d/%d in %s overs (economy %s).",
                        name, ((Number) bw.get("wickets")).intValue(), ((Number) bw.get("runs")).intValue(),
                        bw.get("overs"), bw.get("economy"));
            }
        }

        if (ql.contains("top scorer") || ql.contains("highest scorer") || ql.contains("most runs") || ql.contains("leading scorer")) {
            if (allBatters.isEmpty()) return "No deliveries have been recorded yet, so there is no top scorer yet.";
            Map<String, Object> top = allBatters.stream()
                    .max(Comparator.comparingInt(b -> ((Number) b.get("runs")).intValue()))
                    .orElse(null);
            int bFaced = ((Number) top.get("balls")).intValue();
            return String.format("The top scorer so far is %s with %d runs off %d ball%s (%d fours, %d sixes, SR %s).",
                    top.get("name"), ((Number) top.get("runs")).intValue(), bFaced, bFaced == 1 ? "" : "s",
                    ((Number) top.get("fours")).intValue(), ((Number) top.get("sixes")).intValue(), top.get("strikeRate"));
        }

        if (ql.contains("best bowler") || ql.contains("most wickets") || ql.contains("top wicket") || ql.contains("wicket taker")) {
            if (allBowlers.isEmpty()) return "No deliveries have been bowled yet.";
            Map<String, Object> top = allBowlers.stream()
                    .max(Comparator.comparingInt((Map<String, Object> b) -> ((Number) b.get("wickets")).intValue())
                            .thenComparingDouble(b -> -((Number) b.get("economy")).doubleValue()))
                    .orElse(null);
            return String.format("The leading wicket-taker is %s with %d wicket(s) for %d runs in %s overs (econ %s).",
                    top.get("name"), ((Number) top.get("wickets")).intValue(), ((Number) top.get("runs")).intValue(),
                    top.get("overs"), top.get("economy"));
        }

        if (ql.contains("six") || ql.contains("four") || ql.contains("boundar")) {
            int f = ((Number) inn1.get("fours")).intValue() + ((Number) inn2.get("fours")).intValue();
            int s = ((Number) inn1.get("sixes")).intValue() + ((Number) inn2.get("sixes")).intValue();
            return String.format("Across the current match there have been %d fours and %d sixes (%d boundaries total).", f, s, f + s);
        }

        if (ql.contains("run rate") || ql.contains("crr") || ql.contains("rrr") || ql.contains("required")) {
            Object rrr = scorecard.get("requiredRunRate");
            if (rrr != null) {
                return String.format("Current run rate is %s, and the required run rate is %s (target %s).",
                        scorecard.get("runRate"), rrr, scorecard.get("target"));
            }
            return String.format("The current run rate for %s is %s (%s/%s in %s overs).",
                    active.get("teamShort"), scorecard.get("runRate"),
                    scorecard.get("runs"), scorecard.get("wickets"), scorecard.get("overs"));
        }

        if (ql.contains("target") || ql.contains("need") || ql.contains("chase")) {
            Object target = scorecard.get("target");
            if (target == null) {
                return String.format("First innings is in progress (%s: %s/%s in %s overs), so a target has not been set yet.",
                        inn1.get("teamShort"), inn1.get("runs"), inn1.get("wickets"), inn1.get("overs"));
            }
            return String.format("The target is %s. %s", target, scorecard.get("statusText"));
        }

        if (ql.contains("score") || ql.contains("status") || ql.contains("summary") || ql.contains("match")) {
            return String.format("%s (%s): %s are %s/%s in %s overs (CRR %s). %s",
                    match.getTitle(), match.getStatus(), active.get("teamShort"),
                    scorecard.get("runs"), scorecard.get("wickets"), scorecard.get("overs"),
                    scorecard.get("runRate"), scorecard.get("statusText"));
        }

        return "I can only answer using the live match data available here, and that information isn't in the stored match feed. Try asking about the score, top scorer, best bowler, run rate, boundaries, or target.";
    }

    /**
     * Generates a 3-highlight innings summary when an innings ends (G2).
     */
    public String generateInningsSummary(CricketMatch match, int inningsNum, Map<String, Object> innStats) {
        if (hasLlm()) {
            try {
                String system = "Summarize the completed cricket innings with exactly 3 short bullet highlights using ONLY the JSON stats. Never invent stats.";
                String user = "Innings " + inningsNum + " stats: " + mapper.writeValueAsString(innStats);
                String reply = callLlm(system, user);
                if (reply != null && !reply.isBlank()) {
                    return reply.trim();
                }
                log.warn("LLM innings summary returned empty reply (provider={})", activeProvider());
            } catch (Exception e) {
                log.warn("LLM innings summary failed (provider={}), using grounded fallback: {}", activeProvider(), e.getMessage());
            }
        }
        return deterministicInningsSummary(inningsNum, innStats);
    }

    @SuppressWarnings("unchecked")
    public String deterministicInningsSummary(int inningsNum, Map<String, Object> innStats) {
        String team = String.valueOf(innStats.get("teamShort"));
        int runs = ((Number) innStats.get("runs")).intValue();
        int wkts = ((Number) innStats.get("wickets")).intValue();
        String overs = String.valueOf(innStats.get("overs"));
        int fours = ((Number) innStats.get("fours")).intValue();
        int sixes = ((Number) innStats.get("sixes")).intValue();
        List<Map<String, Object>> batters = (List<Map<String, Object>>) innStats.getOrDefault("batters", List.of());
        List<Map<String, Object>> bowlers = (List<Map<String, Object>>) innStats.getOrDefault("bowlers", List.of());

        String h1 = String.format("• %s posted %d/%d in %s overs (CRR %s).", team, runs, wkts, overs, innStats.get("runRate"));
        String h2 = batters.stream()
                .max(Comparator.comparingInt(b -> ((Number) b.get("runs")).intValue()))
                .map(b -> String.format("• Top knock: %s scored %d (%d) with %d fours and %d sixes.",
                        b.get("name"), ((Number) b.get("runs")).intValue(), ((Number) b.get("balls")).intValue(),
                        ((Number) b.get("fours")).intValue(), ((Number) b.get("sixes")).intValue()))
                .orElse("• Boundaries tally: " + fours + " fours and " + sixes + " sixes.");
        String h3 = bowlers.stream()
                .max(Comparator.comparingInt(b -> ((Number) b.get("wickets")).intValue()))
                .map(b -> String.format("• Bowling highlight: %s finished with %d/%d in %s overs.",
                        b.get("name"), ((Number) b.get("wickets")).intValue(), ((Number) b.get("runs")).intValue(), b.get("overs")))
                .orElse("• Total boundaries hit: " + (fours + sixes) + ".");
        return h1 + "\n" + h2 + "\n" + h3;
    }

    /**
     * Moderates fan chat message. Returns ModerationResult(allowed, reason).
     */
    public ModerationResult moderateChat(String text) {
        if (text == null || text.isBlank()) {
            return new ModerationResult(false, "Message cannot be empty.");
        }
        if (ABUSIVE_PATTERN.matcher(text).find()) {
            return new ModerationResult(false, "Message blocked by AI moderation: abusive or inappropriate language detected.");
        }
        if (hasLlm()) {
            try {
                String system = "You are a strict chat moderator for a family-friendly live cricket fan chat. " +
                        "Reply ONLY with 'ALLOW' if safe or 'BLOCK: <short reason>' if the message contains hate speech, abuse, threats, slurs, harassment, or spam.";
                String reply = callLlm(system, "Message: " + text);
                if (reply == null || reply.isBlank()) {
                    log.warn("LLM moderation returned empty reply (provider={})", activeProvider());
                } else if (reply.trim().toUpperCase(Locale.ROOT).startsWith("BLOCK")) {
                    String reason = reply.contains(":") ? reply.substring(reply.indexOf(':') + 1).trim() : "Inappropriate content";
                    return new ModerationResult(false, "Message blocked by AI moderation: " + reason);
                }
            } catch (Exception e) {
                log.warn("LLM moderation failed (provider={}), allowing after rule check: {}", activeProvider(), e.getMessage());
            }
        }
        return new ModerationResult(true, null);
    }

    private boolean hasLlm() {
        return !geminiKey.isEmpty() || !groqKey.isEmpty() || !openRouterKey.isEmpty();
    }

    private String callLlm(String systemPrompt, String userPrompt) throws Exception {
        if (!geminiKey.isEmpty()) {
            return callGemini(systemPrompt, userPrompt);
        }
        if (!groqKey.isEmpty()) {
            return callOpenAiCompatible(
                    "https://api.groq.com/openai/v1/chat/completions",
                    groqKey, groqModel, systemPrompt, userPrompt);
        }
        return callOpenAiCompatible(
                "https://openrouter.ai/api/v1/chat/completions",
                openRouterKey, openRouterModel, systemPrompt, userPrompt);
    }

    private String callGemini(String systemPrompt, String userPrompt) throws Exception {
        String url = "https://generativelanguage.googleapis.com/v1beta/models/" + geminiModel + ":generateContent?key=" + geminiKey;
        Map<String, Object> body = Map.of(
                "systemInstruction", Map.of("parts", List.of(Map.of("text", systemPrompt))),
                "contents", List.of(Map.of("parts", List.of(Map.of("text", userPrompt)))),
                "generationConfig", Map.of("temperature", 0.2, "maxOutputTokens", 220)
        );
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 300) {
            throw new IllegalStateException("Gemini HTTP " + resp.statusCode() + " (model=" + geminiModel + ")");
        }
        JsonNode root = mapper.readTree(resp.body());
        return root.path("candidates").path(0).path("content").path("parts").path(0).path("text").asText(null);
    }

    private String callOpenAiCompatible(String url, String apiKey, String model,
                                        String systemPrompt, String userPrompt) throws Exception {
        Map<String, Object> body = Map.of(
                "model", model,
                "temperature", 0.2,
                "max_tokens", 220,
                "messages", List.of(
                        Map.of("role", "system", "content", systemPrompt),
                        Map.of("role", "user", "content", userPrompt)
                )
        );
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 300) {
            throw new IllegalStateException("LLM HTTP " + resp.statusCode() + " (model=" + model + ")");
        }
        JsonNode root = mapper.readTree(resp.body());
        return root.path("choices").path(0).path("message").path("content").asText(null);
    }

    private static boolean containsWord(String text, String phrase) {
        return Pattern.compile("\\b" + Pattern.quote(phrase) + "\\b", Pattern.CASE_INSENSITIVE).matcher(text).find();
    }

    private String singleLine(String s, int maxLen) {
        String cleaned = s.replaceAll("\\s+", " ").trim();
        return cleaned.length() <= maxLen ? cleaned : cleaned.substring(0, maxLen - 3) + "...";
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    public record ModerationResult(boolean allowed, String reason) {}
}
