package com.example.app.qa;

import com.example.app.config.QaProperties;
import com.example.app.model.QaModels.DocChunk;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * HTTP-based EmbeddingScorer supporting Gemini (gemini-embedding-001 via batchEmbedContents)
 * and OpenAI/Azure OpenAI embedding endpoints. Lazily batch-embeds and caches chunk
 * vectors once, falling back cleanly to an empty map (BM25-only) on error/timeout.
 */
@Service
public class HttpEmbeddingScorer implements EmbeddingScorer {

    private static final Logger log = LoggerFactory.getLogger(HttpEmbeddingScorer.class);

    private final QaProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final AtomicReference<Map<String, float[]>> cachedChunkVectors = new AtomicReference<>();

    public HttpEmbeddingScorer(QaProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(properties.getEmbedding().getConnectTimeoutMs()))
                .build();
    }

    @Override
    public boolean isConfigured() {
        return properties.getEmbedding().isConfigured();
    }

    @Override
    public Map<String, Double> scoreChunks(String query, List<DocChunk> chunks) {
        if (!isConfigured() || query == null || query.isBlank() || chunks.isEmpty()) {
            return Map.of();
        }
        try {
            Map<String, float[]> chunkVectors = getOrComputeChunkVectors(chunks);
            if (chunkVectors.isEmpty()) {
                return Map.of();
            }
            List<float[]> qVecs = embedBatch(List.of(query));
            if (qVecs.isEmpty()) {
                return Map.of();
            }
            float[] queryVec = qVecs.get(0);
            Map<String, Double> scores = new HashMap<>(chunks.size());
            for (DocChunk chunk : chunks) {
                float[] cVec = chunkVectors.get(chunk.chunkId());
                if (cVec != null) {
                    scores.put(chunk.chunkId(), cosineSimilarity(queryVec, cVec));
                }
            }
            return scores;
        } catch (Exception ex) {
            log.warn("Embedding scoring failed ({}); falling back to lexical BM25 only.", ex.getMessage());
            return Map.of();
        }
    }

    private Map<String, float[]> getOrComputeChunkVectors(List<DocChunk> chunks) throws Exception {
        Map<String, float[]> existing = cachedChunkVectors.get();
        if (existing != null && existing.size() == chunks.size()) {
            return existing;
        }
        synchronized (this) {
            existing = cachedChunkVectors.get();
            if (existing != null && existing.size() == chunks.size()) {
                return existing;
            }
            List<String> texts = new ArrayList<>(chunks.size());
            for (DocChunk chunk : chunks) {
                texts.add(chunk.title() + "\n" + chunk.text());
            }
            List<float[]> vectors = embedBatch(texts);
            if (vectors.size() != chunks.size()) {
                throw new IllegalStateException("Expected " + chunks.size() + " embeddings, got " + vectors.size());
            }
            Map<String, float[]> computed = new HashMap<>(chunks.size());
            for (int i = 0; i < chunks.size(); i++) {
                computed.put(chunks.get(i).chunkId(), vectors.get(i));
            }
            Map<String, float[]> frozen = Collections.unmodifiableMap(computed);
            cachedChunkVectors.set(frozen);
            return frozen;
        }
    }

    private List<float[]> embedBatch(List<String> texts) throws Exception {
        QaProperties.Embedding cfg = properties.getEmbedding();
        String provider = cfg.getProvider() == null ? "gemini" : cfg.getProvider().trim().toLowerCase();
        return (provider.equals("openai") || provider.equals("azure"))
                ? callOpenAiBatchEmbedding(cfg, texts)
                : callGeminiBatchEmbedding(cfg, texts);
    }

    private List<float[]> callGeminiBatchEmbedding(QaProperties.Embedding cfg, List<String> texts) throws Exception {
        String model = (cfg.getModel() == null || cfg.getModel().isBlank())
                ? "gemini-embedding-001"
                : cfg.getModel().trim();
        String url = (cfg.getEndpoint() == null || cfg.getEndpoint().isBlank())
                ? "https://generativelanguage.googleapis.com/v1beta/models/" + model + ":batchEmbedContents"
                : cfg.getEndpoint().trim();

        List<Map<String, Object>> requests = new ArrayList<>(texts.size());
        for (String text : texts) {
            requests.add(Map.of(
                    "model", "models/" + model,
                    "content", Map.of("parts", List.of(Map.of("text", text)))
            ));
        }

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofMillis(cfg.getReadTimeoutMs()))
                .header("Content-Type", "application/json")
                .header("x-goog-api-key", cfg.getApiKey().trim())
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(Map.of("requests", requests))))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("Gemini embedding HTTP " + response.statusCode());
        }
        JsonNode embeddingsNode = objectMapper.readTree(response.body()).path("embeddings");
        List<float[]> vectors = new ArrayList<>(embeddingsNode.size());
        for (JsonNode item : embeddingsNode) {
            vectors.add(toFloatArray(item.path("values")));
        }
        return vectors;
    }

    private List<float[]> callOpenAiBatchEmbedding(QaProperties.Embedding cfg, List<String> texts) throws Exception {
        String url = (cfg.getEndpoint() == null || cfg.getEndpoint().isBlank())
                ? "https://api.openai.com/v1/embeddings"
                : cfg.getEndpoint().trim();
        String model = (cfg.getModel() == null || cfg.getModel().isBlank())
                ? "text-embedding-3-small"
                : cfg.getModel().trim();

        Map<String, Object> body = Map.of(
                "model", model,
                "input", texts
        );

        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofMillis(cfg.getReadTimeoutMs()))
                .header("Content-Type", "application/json");
        if (url.contains("openai.azure.com")) {
            builder.header("api-key", cfg.getApiKey().trim());
        } else {
            builder.header("Authorization", "Bearer " + cfg.getApiKey().trim());
        }

        HttpRequest request = builder
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("OpenAI/Azure embedding HTTP " + response.statusCode());
        }
        JsonNode dataNode = objectMapper.readTree(response.body()).path("data");
        List<float[]> vectors = new ArrayList<>(dataNode.size());
        for (JsonNode item : dataNode) {
            vectors.add(toFloatArray(item.path("embedding")));
        }
        return vectors;
    }

    private static float[] toFloatArray(JsonNode arrayNode) {
        if (!arrayNode.isArray() || arrayNode.isEmpty()) {
            throw new IllegalStateException("Empty embedding vector in response.");
        }
        float[] vec = new float[arrayNode.size()];
        for (int i = 0; i < arrayNode.size(); i++) {
            vec[i] = (float) arrayNode.get(i).asDouble();
        }
        return vec;
    }

    public static double cosineSimilarity(float[] a, float[] b) {
        if (a.length != b.length || a.length == 0) {
            return 0.0;
        }
        double dot = 0.0;
        double normA = 0.0;
        double normB = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            normA += a[i] * a[i];
            normB += b[i] * b[i];
        }
        double denom = Math.sqrt(normA) * Math.sqrt(normB);
        return denom == 0.0 ? 0.0 : dot / denom;
    }
}
