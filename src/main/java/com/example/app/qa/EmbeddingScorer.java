package com.example.app.qa;

import com.example.app.model.QaModels.DocChunk;
import java.util.List;
import java.util.Map;

/**
 * Computes semantic similarity scores between a user query and document chunks
 * using vector embeddings. Implementations return chunkId -> cosine similarity
 * in [-1.0, 1.0], or an empty map when unconfigured or unavailable.
 */
public interface EmbeddingScorer {

    boolean isConfigured();

    Map<String, Double> scoreChunks(String query, List<DocChunk> chunks);
}
