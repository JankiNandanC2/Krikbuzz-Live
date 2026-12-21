package com.krikbuzz.service;

import com.krikbuzz.model.UserAccount;
import com.krikbuzz.repo.UserRepository;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

@Service
public class AuthService {

    private final UserRepository userRepository;
    private final JwtService jwtService;
    private final BCryptPasswordEncoder passwordEncoder = new BCryptPasswordEncoder();

    public AuthService(UserRepository userRepository, JwtService jwtService) {
        this.userRepository = userRepository;
        this.jwtService = jwtService;
    }

    public Map<String, Object> signup(String email, String password, String name) {
        if (email == null || email.isBlank() || !email.contains("@")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Valid email is required");
        }
        if (password == null || password.length() < 6) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Password must be at least 6 characters");
        }
        if (name == null || name.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Name is required");
        }

        String normalizedEmail = email.toLowerCase().trim();
        if (userRepository.existsByEmailIgnoreCase(normalizedEmail)) {
            throw new ApiException(HttpStatus.CONFLICT, "EMAIL_EXISTS", "An account with this email already exists");
        }

        // Public signup always assigns the least-privileged role "fan".
        UserAccount user = new UserAccount(
                normalizedEmail,
                passwordEncoder.encode(password),
                name.trim(),
                "fan"
        );
        user = userRepository.save(user);
        return buildAuthResponse(user);
    }

    public Map<String, Object> login(String email, String password) {
        if (email == null || email.isBlank() || password == null || password.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Email and password are required");
        }
        UserAccount user = userRepository.findByEmailIgnoreCase(email.trim())
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Invalid email or password"));
        if (!passwordEncoder.matches(password, user.getPasswordHash())) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Invalid email or password");
        }
        return buildAuthResponse(user);
    }

    public JwtService.TokenClaims requireUser(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Missing Bearer token");
        }
        String token = header.substring(7).trim();
        return jwtService.parseAndVerify(token)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_TOKEN", "Invalid or expired token"));
    }

    public JwtService.TokenClaims optionalUser(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            return null;
        }
        return jwtService.parseAndVerify(header.substring(7).trim()).orElse(null);
    }

    public JwtService.TokenClaims requireAdmin(HttpServletRequest request) {
        JwtService.TokenClaims claims = requireUser(request);
        if (!claims.isAdmin()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Admin role required");
        }
        return claims;
    }

    public UserAccount ensureSeedUser(String email, String password, String name, String role) {
        return userRepository.findByEmailIgnoreCase(email)
                .orElseGet(() -> userRepository.save(new UserAccount(
                        email,
                        passwordEncoder.encode(password),
                        name,
                        role
                )));
    }

    private Map<String, Object> buildAuthResponse(UserAccount user) {
        String token = jwtService.createToken(user.getId(), user.getEmail(), user.getName(), user.getRole());
        Map<String, Object> userDto = new LinkedHashMap<>();
        userDto.put("id", user.getId());
        userDto.put("email", user.getEmail());
        userDto.put("name", user.getName());
        userDto.put("role", user.getRole());

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("token", token);
        res.put("user", userDto);
        return res;
    }
}
