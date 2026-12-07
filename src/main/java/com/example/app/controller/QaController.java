package com.example.app.controller;

import com.example.app.config.IpRateLimiter;
import com.example.app.model.QaModels.AskRequest;
import com.example.app.model.QaModels.AskResponse;
import com.example.app.model.QaModels.ConfigStatusResponse;
import com.example.app.model.QaModels.DocArticle;
import com.example.app.model.QaModels.EvaluateResponse;
import com.example.app.model.QaModels.ExampleQuestion;
import com.example.app.qa.QaService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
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

    private final QaService qaService;
    private final IpRateLimiter rateLimiter;

    public QaController(QaService qaService, IpRateLimiter rateLimiter) {
        this.qaService = qaService;
        this.rateLimiter = rateLimiter;
    }

    @PostMapping("/ask")
    public ResponseEntity<?> ask(
            @RequestBody(required = false) AskRequest request,
            HttpServletRequest httpRequest) {
        if (request == null) {
            throw new IllegalArgumentException("Request body is required.");
        }
        if (!rateLimiter.allow(httpRequest)) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(Map.of("error", "Rate limit exceeded. Please wait a minute and retry."));
        }
        boolean useLlm = request.useLlm() != null ? request.useLlm() : qaService.isLlmConfigured();
        AskResponse response = qaService.ask(request.question(), useLlm);
        return ResponseEntity.ok(response);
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
