package com.example.app.controller;

import com.example.app.config.QaProperties;
import com.example.app.model.QaModels.AskRequest;
import com.example.app.model.QaModels.AskResponse;
import com.example.app.model.QaModels.ConfigStatusResponse;
import com.example.app.model.QaModels.DocArticle;
import com.example.app.model.QaModels.EvaluateResponse;
import com.example.app.model.QaModels.ExampleQuestion;
import com.example.app.qa.QaService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class QaController {

    private static final long WINDOW_MS = 60_000L;

    private final QaService qaService;
    private final QaProperties properties;
    private final ConcurrentHashMap<String, Deque<Long>> requestTimestampsByIp = new ConcurrentHashMap<>();

    public QaController(QaService qaService, QaProperties properties) {
        this.qaService = qaService;
        this.properties = properties;
    }

    @PostMapping("/ask")
    public ResponseEntity<?> ask(
            @RequestBody(required = false) AskRequest request,
            HttpServletRequest httpRequest) {
        if (request == null) {
            throw new IllegalArgumentException("Request body is required.");
        }
        String clientIp = extractClientIp(httpRequest);
        if (!allowRequest(clientIp)) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(Map.of("error", "Rate limit exceeded. Please wait a minute and retry."));
        }
        boolean useLlm = request.useLlm() != null ? request.useLlm() : qaService.isLlmConfigured();
        AskResponse response = qaService.ask(request.question(), useLlm);
        return ResponseEntity.ok(response);
    }

    private boolean allowRequest(String clientIp) {
        int limit = properties.getRateLimitPerMinute();
        if (limit <= 0) {
            return true;
        }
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

    @GetMapping("/docs")
    public List<DocArticle> getDocs() {
        return qaService.getDocs();
    }

    @GetMapping("/questions")
    public List<ExampleQuestion> getExampleQuestions() {
        return qaService.getExampleQuestions();
    }

    @GetMapping("/evaluate")
    public EvaluateResponse evaluate() {
        return qaService.evaluateSeedQuestions();
    }

    @GetMapping("/config")
    public ConfigStatusResponse getConfig() {
        return qaService.getConfigStatus();
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> handleBadRequest(IllegalArgumentException ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of("error", ex.getMessage()));
    }
}
