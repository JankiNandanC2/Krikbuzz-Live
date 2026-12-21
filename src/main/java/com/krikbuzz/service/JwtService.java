package com.krikbuzz.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

@Service
public class JwtService {

    private static final String HMAC_ALGO = "HmacSHA256";
    private final byte[] secretBytes;
    private final long expirationMs;
    private final ObjectMapper mapper;

    public JwtService(
            @Value("${krikbuzz.jwt.secret}") String secret,
            @Value("${krikbuzz.jwt.expiration-ms}") long expirationMs,
            ObjectMapper mapper) {
        this.secretBytes = secret.getBytes(StandardCharsets.UTF_8);
        this.expirationMs = expirationMs;
        this.mapper = mapper;
    }

    public String createToken(Long userId, String email, String name, String role) {
        try {
            String header = base64Url(mapper.writeValueAsBytes(Map.of("alg", "HS256", "typ", "JWT")));
            long nowSec = Instant.now().getEpochSecond();
            long expSec = nowSec + (expirationMs / 1000);

            Map<String, Object> claims = new LinkedHashMap<>();
            claims.put("sub", String.valueOf(userId));
            claims.put("email", email);
            claims.put("name", name);
            claims.put("role", role);
            claims.put("iat", nowSec);
            claims.put("exp", expSec);

            String payload = base64Url(mapper.writeValueAsBytes(claims));
            String signingInput = header + "." + payload;
            String sig = base64Url(sign(signingInput));
            return signingInput + "." + sig;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to sign JWT", e);
        }
    }

    public Optional<TokenClaims> parseAndVerify(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        try {
            String[] parts = token.trim().split("\\.");
            if (parts.length != 3) {
                return Optional.empty();
            }
            String signingInput = parts[0] + "." + parts[1];
            byte[] expectedSig = sign(signingInput);
            byte[] actualSig = Base64.getUrlDecoder().decode(parts[2]);
            if (!MessageDigest.isEqual(expectedSig, actualSig)) {
                return Optional.empty();
            }
            byte[] payloadBytes = Base64.getUrlDecoder().decode(parts[1]);
            Map<String, Object> claims = mapper.readValue(payloadBytes, new TypeReference<>() {});
            long exp = ((Number) claims.get("exp")).longValue();
            if (Instant.now().getEpochSecond() > exp) {
                return Optional.empty();
            }
            Long userId = Long.parseLong(String.valueOf(claims.get("sub")));
            String email = String.valueOf(claims.get("email"));
            String name = String.valueOf(claims.get("name"));
            String role = String.valueOf(claims.get("role"));
            return Optional.of(new TokenClaims(userId, email, name, role));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private byte[] sign(String input) throws Exception {
        Mac mac = Mac.getInstance(HMAC_ALGO);
        mac.init(new SecretKeySpec(secretBytes, HMAC_ALGO));
        return mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
    }

    private String base64Url(byte[] data) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
    }

    public record TokenClaims(Long userId, String email, String name, String role) {
        public boolean isAdmin() {
            return "admin".equalsIgnoreCase(role);
        }
    }
}
