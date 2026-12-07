package com.example.app.controller;

import com.example.app.config.IpRateLimiter;
import com.example.app.model.QaModels.ChatRequest;
import com.example.app.model.QaModels.ChatResponse;
import com.example.app.qa.ChatService;
import com.example.app.qa.QaService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Parallel conversational endpoint with session context saving.
 */
@RestController
@RequestMapping("/api/chat")
public class ChatController {

    private final ChatService chatService;
    private final QaService qaService;
    private final IpRateLimiter rateLimiter;

    public ChatController(ChatService chatService, QaService qaService, IpRateLimiter rateLimiter) {
        this.chatService = chatService;
        this.qaService = qaService;
        this.rateLimiter = rateLimiter;
    }

    @PostMapping
    public ResponseEntity<?> chat(
            @RequestBody(required = false) ChatRequest request,
            HttpServletRequest httpRequest) {
        if (request == null) {
            throw new IllegalArgumentException("Request body is required.");
        }
        if (!rateLimiter.allow(httpRequest)) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(Map.of("error", "Rate limit exceeded. Please wait a minute and retry."));
        }
        boolean useLlm = request.useLlm() != null ? request.useLlm() : qaService.isLlmConfigured();
        ChatResponse response = chatService.chat(request, useLlm);
        return ResponseEntity.ok(response);
    }

    @DeleteMapping("/{sessionId}")
    public ResponseEntity<Map<String, String>> clearSession(@PathVariable String sessionId) {
        chatService.clearSession(sessionId);
        return ResponseEntity.ok(Map.of("status", "cleared"));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> handleBadRequest(IllegalArgumentException ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of("error", ex.getMessage()));
    }
}
