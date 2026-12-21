package com.krikbuzz.service;

import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Sliding-window rate limiter (default: 5 messages per 10 seconds per key).
 */
@Service
public class RateLimitService {

    private static final int MAX_MESSAGES = 5;
    private static final long WINDOW_MS = 10_000L;

    private final Map<String, Deque<Long>> buckets = new ConcurrentHashMap<>();

    public boolean allow(String key) {
        long now = System.currentTimeMillis();
        Deque<Long> timestamps = buckets.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (timestamps) {
            while (!timestamps.isEmpty() && now - timestamps.peekFirst() >= WINDOW_MS) {
                timestamps.pollFirst();
            }
            if (timestamps.size() >= MAX_MESSAGES) {
                return false;
            }
            timestamps.addLast(now);
            return true;
        }
    }

    public int retryAfterSeconds(String key) {
        Deque<Long> timestamps = buckets.get(key);
        if (timestamps == null) return 1;
        synchronized (timestamps) {
            if (timestamps.isEmpty()) return 1;
            long remaining = WINDOW_MS - (System.currentTimeMillis() - timestamps.peekFirst());
            return (int) Math.max(1, Math.ceil(remaining / 1000.0));
        }
    }
}
