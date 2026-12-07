package com.example.app.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Externalized retrieval thresholds, guardrails, optional embedding scorer,
 * and optional grounded LLM configuration.
 */
@ConfigurationProperties(prefix = "qa")
public class QaProperties {

    private double confidenceThreshold = 0.48;
    private double coverageThreshold = 0.50;
    private double semanticPassThreshold = 0.72;
    private double ambiguityMargin = 0.08;
    private int maxQuestionChars = 500;
    private int chunkTargetChars = 400;
    private int rateLimitPerMinute = 60;
    private int cacheTtlSeconds = 600;
    private String docsResource = "classpath:/data/docs.json";
    private String questionsResource = "classpath:/data/example_questions.json";
    private Embedding embedding = new Embedding();
    private Llm llm = new Llm();

    public double getConfidenceThreshold() {
        return confidenceThreshold;
    }

    public void setConfidenceThreshold(double confidenceThreshold) {
        this.confidenceThreshold = confidenceThreshold;
    }

    public double getCoverageThreshold() {
        return coverageThreshold;
    }

    public void setCoverageThreshold(double coverageThreshold) {
        this.coverageThreshold = coverageThreshold;
    }

    public double getSemanticPassThreshold() {
        return semanticPassThreshold;
    }

    public void setSemanticPassThreshold(double semanticPassThreshold) {
        this.semanticPassThreshold = semanticPassThreshold;
    }

    public double getAmbiguityMargin() {
        return ambiguityMargin;
    }

    public void setAmbiguityMargin(double ambiguityMargin) {
        this.ambiguityMargin = ambiguityMargin;
    }

    public int getMaxQuestionChars() {
        return maxQuestionChars;
    }

    public void setMaxQuestionChars(int maxQuestionChars) {
        this.maxQuestionChars = maxQuestionChars;
    }

    public int getChunkTargetChars() {
        return chunkTargetChars;
    }

    public void setChunkTargetChars(int chunkTargetChars) {
        this.chunkTargetChars = chunkTargetChars;
    }

    public int getRateLimitPerMinute() {
        return rateLimitPerMinute;
    }

    public void setRateLimitPerMinute(int rateLimitPerMinute) {
        this.rateLimitPerMinute = rateLimitPerMinute;
    }

    public int getCacheTtlSeconds() {
        return cacheTtlSeconds;
    }

    public void setCacheTtlSeconds(int cacheTtlSeconds) {
        this.cacheTtlSeconds = cacheTtlSeconds;
    }

    public String getDocsResource() {
        return docsResource;
    }

    public void setDocsResource(String docsResource) {
        this.docsResource = docsResource;
    }

    public String getQuestionsResource() {
        return questionsResource;
    }

    public void setQuestionsResource(String questionsResource) {
        this.questionsResource = questionsResource;
    }

    public Embedding getEmbedding() {
        return embedding;
    }

    public void setEmbedding(Embedding embedding) {
        this.embedding = embedding;
    }

    public Llm getLlm() {
        return llm;
    }

    public void setLlm(Llm llm) {
        this.llm = llm;
    }

    public static class Embedding {
        private boolean enabled = true;
        private String provider = "gemini";
        private String apiKey = "";
        private String endpoint = "";
        private String model = "";
        private int connectTimeoutMs = 1500;
        private int readTimeoutMs = 3000;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getProvider() {
            return provider;
        }

        public void setProvider(String provider) {
            this.provider = provider;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }

        public String getEndpoint() {
            return endpoint;
        }

        public void setEndpoint(String endpoint) {
            this.endpoint = endpoint;
        }

        public String getModel() {
            return model;
        }

        public void setModel(String model) {
            this.model = model;
        }

        public int getConnectTimeoutMs() {
            return connectTimeoutMs;
        }

        public void setConnectTimeoutMs(int connectTimeoutMs) {
            this.connectTimeoutMs = connectTimeoutMs;
        }

        public int getReadTimeoutMs() {
            return readTimeoutMs;
        }

        public void setReadTimeoutMs(int readTimeoutMs) {
            this.readTimeoutMs = readTimeoutMs;
        }

        public boolean isConfigured() {
            return enabled && apiKey != null && !apiKey.isBlank();
        }
    }

    public static class Llm {
        private String provider = "gemini";
        private String apiKey = "";
        private String endpoint = "";
        private String model = "";
        private int connectTimeoutMs = 1500;
        private int readTimeoutMs = 3000;

        public String getProvider() {
            return provider;
        }

        public void setProvider(String provider) {
            this.provider = provider;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }

        public String getEndpoint() {
            return endpoint;
        }

        public void setEndpoint(String endpoint) {
            this.endpoint = endpoint;
        }

        public String getModel() {
            return model;
        }

        public void setModel(String model) {
            this.model = model;
        }

        public int getConnectTimeoutMs() {
            return connectTimeoutMs;
        }

        public void setConnectTimeoutMs(int connectTimeoutMs) {
            this.connectTimeoutMs = connectTimeoutMs;
        }

        public int getReadTimeoutMs() {
            return readTimeoutMs;
        }

        public void setReadTimeoutMs(int readTimeoutMs) {
            this.readTimeoutMs = readTimeoutMs;
        }

        public boolean isConfigured() {
            return apiKey != null && !apiKey.isBlank();
        }
    }
}
