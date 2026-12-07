package com.example.app.qa;

import com.example.app.config.QaProperties;
import com.example.app.model.QaModels.DocChunk;
import com.example.app.model.QaModels.ScoreBreakdown;
import com.example.app.model.QaModels.ScoredChunk;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * Hybrid DocumentRetriever that fuses lexical BM25 rankings with dense vector
 * cosine similarities using Reciprocal Rank Fusion (RRF). Automatically runs
 * deterministic BM25-only when no embedding API key is configured or on timeout.
 */
@Component
@Primary
public class HybridDocumentRetriever implements DocumentRetriever {

    private static final int RRF_K = 60;
    private static final double MAX_RRF = 2.0 / (RRF_K + 1.0);

    private final DocsIndex index;
    private final InMemoryBm25Retriever bm25Retriever;
    private final EmbeddingScorer embeddingScorer;
    private final QaProperties properties;

    public HybridDocumentRetriever(
            DocsIndex index,
            InMemoryBm25Retriever bm25Retriever,
            EmbeddingScorer embeddingScorer,
            QaProperties properties) {
        this.index = index;
        this.bm25Retriever = bm25Retriever;
        this.embeddingScorer = embeddingScorer;
        this.properties = properties;
    }

    public boolean isHybridActive() {
        return embeddingScorer.isConfigured();
    }

    public RetrievalResult retrieveWithMode(String query, int topK) {
        if (!embeddingScorer.isConfigured()) {
            // Pure inverted-index posting-list lookup (O(postings), never scans unrelated chunks).
            return new RetrievalResult(bm25Retriever.retrieve(query, topK), "LEXICAL_BM25", false);
        }

        List<ScoredChunk> lexicalAll = bm25Retriever.retrieveAllChunks(query);
        if (lexicalAll.isEmpty()) {
            return new RetrievalResult(List.of(), "LEXICAL_BM25", false);
        }

        List<DocChunk> allChunks = index.getChunks();
        Map<String, Double> rawCosineMap = embeddingScorer.scoreChunks(query, allChunks);
        if (rawCosineMap.isEmpty()) {
            List<ScoredChunk> lexicalTop = lexicalAll.stream()
                    .filter(sc -> sc.breakdown().bm25Raw() > 0.0 || sc.breakdown().titleScore() > 0.0)
                    .limit(topK)
                    .toList();
            return new RetrievalResult(lexicalTop, "LEXICAL_BM25", true);
        }

        Map<String, Integer> bm25Rank = new HashMap<>(lexicalAll.size());
        int n = lexicalAll.size();
        for (int i = 0; i < n; i++) {
            ScoredChunk sc = lexicalAll.get(i);
            bm25Rank.put(sc.chunk().chunkId(), sc.breakdown().bm25Raw() > 0.0 ? (i + 1) : (n + 10));
        }

        List<Map.Entry<String, Double>> semanticSorted = rawCosineMap.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                .toList();
        Map<String, Integer> vecRank = new HashMap<>(semanticSorted.size());
        for (int i = 0; i < semanticSorted.size(); i++) {
            vecRank.put(semanticSorted.get(i).getKey(), i + 1);
        }

        List<ScoredChunk> fused = new ArrayList<>(lexicalAll.size());
        for (ScoredChunk sc : lexicalAll) {
            String chunkId = sc.chunk().chunkId();
            double semanticScore = Math.max(0.0, rawCosineMap.getOrDefault(chunkId, 0.0));
            int rLex = bm25Rank.getOrDefault(chunkId, n + 10);
            int rVec = vecRank.getOrDefault(chunkId, n + 10);

            double rrfRaw = (1.0 / (RRF_K + rLex)) + (1.0 / (RRF_K + rVec));
            double rrfNorm = Math.min(1.0, rrfRaw / MAX_RRF);

            ScoreBreakdown b = sc.breakdown();
            double hybridCore = 0.45 * b.bm25Ratio()
                    + 0.35 * semanticScore
                    + 0.10 * b.coverage()
                    + 0.10 * b.titleScore();
            double strongSemanticLift = semanticScore >= properties.getSemanticPassThreshold()
                    ? semanticScore * 0.85
                    : 0.0;
            double combinedConfidence = Math.max(sc.confidence(), Math.max(hybridCore, strongSemanticLift))
                    * b.qualifierFactor();

            ScoreBreakdown fusedBreakdown = new ScoreBreakdown(
                    b.bm25Raw(),
                    b.bm25Ratio(),
                    b.coverage(),
                    b.titleScore(),
                    round3(semanticScore),
                    round3(rrfNorm),
                    b.qualifierFactor()
            );

            fused.add(new ScoredChunk(
                    sc.chunk(),
                    round3(combinedConfidence),
                    fusedBreakdown,
                    sc.qualifierMismatch(),
                    sc.tierMismatchReason(),
                    sc.matchedTerms(),
                    sc.synonymMatchedTerms(),
                    sc.unmatchedTerms()
            ));
        }

        fused.sort(Comparator.comparingDouble((ScoredChunk sc) -> sc.breakdown().rrfScore()).reversed()
                .thenComparingDouble(sc -> -sc.confidence())
                .thenComparingInt(sc -> sc.chunk().chunkIndex()));

        List<ScoredChunk> top = fused.size() <= topK ? fused : fused.subList(0, topK);
        return new RetrievalResult(top, "HYBRID_RRF", false);
    }

    @Override
    public List<ScoredChunk> retrieve(String query, int topK) {
        return retrieveWithMode(query, topK).chunks();
    }

    public record RetrievalResult(List<ScoredChunk> chunks, String retrievalMode, boolean embeddingFallback) {
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
