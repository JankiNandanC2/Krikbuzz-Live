package com.krikbuzz.controller;

import com.krikbuzz.service.AuthService;
import com.krikbuzz.service.JwtService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/signup")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> signup(@RequestBody Map<String, String> body) {
        return authService.signup(
                body.get("email"),
                body.get("password"),
                body.get("name")
        );
    }

    @PostMapping("/login")
    public Map<String, Object> login(@RequestBody Map<String, String> body) {
        return authService.login(
                body.get("email"),
                body.get("password")
        );
    }

    @GetMapping("/me")
    public Map<String, Object> me(HttpServletRequest request) {
        JwtService.TokenClaims claims = authService.requireUser(request);
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("id", claims.userId());
        user.put("email", claims.email());
        user.put("name", claims.name());
        user.put("role", claims.role());
        return Map.of("user", user);
    }
}
