package com.krikbuzz.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.Arrays;

/**
 * In production profile (SPRING_PROFILES_ACTIVE=prod or APP_ENV=production),
 * fail fast at startup if JWT_SECRET or ADMIN_PASSWORD are missing or still set to dev defaults.
 */
@Component
public class StartupSecurityValidator {

    public static final String DEV_JWT_DEFAULT = "krikbuzz-live-dev-secret-change-me-in-production-2026-x9k2";
    public static final String DEV_ADMIN_DEFAULT = "Admin@123";

    private final Environment env;
    private final String jwtSecret;
    private final String adminPassword;

    public StartupSecurityValidator(
            Environment env,
            @Value("${krikbuzz.jwt.secret:}") String jwtSecret,
            @Value("${krikbuzz.admin.password:}") String adminPassword) {
        this.env = env;
        this.jwtSecret = jwtSecret == null ? "" : jwtSecret.trim();
        this.adminPassword = adminPassword == null ? "" : adminPassword.trim();
    }

    @EventListener(ApplicationReadyEvent.class)
    public void validateOnStartup() {
        validate(isProd(), jwtSecret, adminPassword);
    }

    public boolean isProd() {
        boolean prodProfile = Arrays.stream(env.getActiveProfiles())
                .anyMatch(p -> "prod".equalsIgnoreCase(p) || "production".equalsIgnoreCase(p));
        String appEnv = env.getProperty("APP_ENV", "");
        return prodProfile || "prod".equalsIgnoreCase(appEnv) || "production".equalsIgnoreCase(appEnv);
    }

    public static void validate(boolean isProd, String jwtSecret, String adminPassword) {
        if (!isProd) {
            return;
        }
        if (jwtSecret == null || jwtSecret.isBlank() || DEV_JWT_DEFAULT.equals(jwtSecret) || jwtSecret.length() < 32) {
            throw new IllegalStateException(
                    "Production startup aborted: JWT_SECRET must be set to a unique secret of at least 32 characters.");
        }
        if (adminPassword == null || adminPassword.isBlank() || DEV_ADMIN_DEFAULT.equals(adminPassword)) {
            throw new IllegalStateException(
                    "Production startup aborted: ADMIN_PASSWORD must be explicitly configured (cannot use dev default).");
        }
    }
}
