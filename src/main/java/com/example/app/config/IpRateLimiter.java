package com.example.app.config;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * Shared sliding-window per-IP rate limiter for Q&amp;A and Chat API endpoints.
 */
@Component
public class IpRateLimiter {

    private static final long WINDOW_MS = 60_000L;

    private final QaProperties properties;
    private final ConcurrentHashMap<String, Deque<Long>> requestTimestampsByIp = new ConcurrentHashMap<>();

    public IpRateLimiter(QaProperties properties) {
        this.properties = properties;
    }

    public boolean allow(HttpServletRequest request) {
        int limit = properties.getRateLimitPerMinute();
        if (limit <= 0) {
            return true;
        }
        String clientIp = extractClientIp(request);
        long now = System.currentTimeMillis();
        Deque<Long> timestamps = requestTimestampsByIp.computeIfAbsent(clientIp, ignored -> new ArrayDeque<>());
        synchronized (timestamps) {
            while (!timestamps.isEmpty() && (now - timestamps.peekFirst()) >= WINDOW_MS) {
                timestamps.pollFirst();
            }
            if (timestamps.size() >= limit) {
                return false;
            }
            timestamps.addLast(now);
            return true;
        }
    }

    private static String extractClientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            int comma = forwarded.indexOf(',');
            return (comma > 0 ? forwarded.substring(0, comma) : forwarded).trim();
        }
        String remote = request.getRemoteAddr();
        return remote == null || remote.isBlank() ? "unknown" : remote;
    }
}
