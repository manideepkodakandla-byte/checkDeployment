package com.example.app.qa;

import com.example.app.model.QaModels.ScoredChunk;
import java.util.List;

/**
 * Port interface for document chunk retrieval.
 * Keeps v1 lexical BM25, optional hybrid RRF (BM25 + embeddings), and future
 * external search adapters (Postgres/OpenSearch) behind a single contract.
 */
public interface DocumentRetriever {

    List<ScoredChunk> retrieve(String query, int topK);
}
