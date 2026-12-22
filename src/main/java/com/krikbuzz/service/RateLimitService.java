package com.krikbuzz.service;

import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Sliding-window rate limiter supporting configurable limits per key.
 * Default chat limit: 5 messages per 10 seconds per user.
 * Ask endpoint limit: 10 requests per 60 seconds per IP.
 */
@Service
public class RateLimitService {

    private static final int DEFAULT_MAX_MESSAGES = 5;
    private static final long DEFAULT_WINDOW_MS = 10_000L;

    private final Map<String, Deque<Long>> buckets = new ConcurrentHashMap<>();

    public boolean allow(String key) {
        return allow(key, DEFAULT_MAX_MESSAGES, DEFAULT_WINDOW_MS);
    }

    public boolean allow(String key, int maxRequests, long windowMs) {
        long now = System.currentTimeMillis();
        Deque<Long> timestamps = buckets.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (timestamps) {
            while (!timestamps.isEmpty() && now - timestamps.peekFirst() >= windowMs) {
                timestamps.pollFirst();
            }
            if (timestamps.size() >= maxRequests) {
                return false;
            }
            timestamps.addLast(now);
            return true;
        }
    }

    public int retryAfterSeconds(String key) {
        return retryAfterSeconds(key, DEFAULT_WINDOW_MS);
    }

    public int retryAfterSeconds(String key, long windowMs) {
        Deque<Long> timestamps = buckets.get(key);
        if (timestamps == null) return 1;
        synchronized (timestamps) {
            if (timestamps.isEmpty()) return 1;
            long remaining = windowMs - (System.currentTimeMillis() - timestamps.peekFirst());
            return (int) Math.max(1, Math.ceil(remaining / 1000.0));
        }
    }
}
