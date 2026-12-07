# Solstice Learning — Docs Q&A Assistant (Case Study 5)

Full-stack Docs Q&A assistant (**Java 21**, **Spring Boot 3.5**, **React + Vite**, packaged for **Google Cloud Run**). Answers plain-English admin questions directly from documentation and strictly abstains (*"I don't have an answer for that."*) when docs do not cover a query.

## What Was Built
- **Sentence-Aware Indexing (`DocsIndex`):** Splits articles on sentence boundaries (~400 chars, 1-sentence overlap) into an immutable inverted index without dropping short docs (`D-02`, `D-05`) or trailing limits.
- **Hybrid Retrieval (`HybridDocumentRetriever` + `InMemoryBm25Retriever` + `HttpEmbeddingScorer`):** Combines BM25 (stopword removal, stemming, brand downweighting, domain synonyms, title boost, query-ideal normalization) with optional dense embeddings (`gemini-embedding-001` / `text-embedding-3-small`) via **Reciprocal Rank Fusion (RRF)**, falling back automatically to `LEXICAL_BM25` when unconfigured or on timeout.
- **Zero-Hallucination Gate (`QaService`):** Enforces confidence (`>= 0.48`), weighted coverage (`>= 0.50` or semantic cosine `>= 0.72`), qualifier mismatch guard (`0.25x` on plan tier, billing cadence, export format, or auth protocol), ambiguity margin (`< 0.08`), negation policy notice, and multi-part clause splitting.
- **Extractive Spotlight, Grounded LLM & Hardening (`OptionalLlmService`, `QaController`, `SecurityHeadersFilter`):** Highlights answering sentence(s); when `QA_LLM_API_KEY` is set, summarizes only the winning chunk with prompt-injection XML delimiters and automatic extractive fallback. Includes bounded LRU/TTL FAQ caching (`600s` / `200` entries), per-IP rate limiting (`60/min` → `429`), and CSP/security headers.
- **Customer-First React UI (`frontend/src/App.jsx`):** Clean answer + highlighted passage by default, plus a **Demo / Debug** toggle for the Retrieval Inspector and live `5/5` Seed Eval tab.

## Requirement-to-File Map
| Requirement | Implementation File(s) |
| :--- | :--- |
| Sentence-aware chunking & inverted index | `src/main/java/com/example/app/qa/DocsIndex.java` |
| Tokenization, stemming, synonyms, tier/negation rules | `src/main/java/com/example/app/qa/TextProcessor.java` |
| Lexical BM25, ideal normalization, coverage & tier guard | `src/main/java/com/example/app/qa/InMemoryBm25Retriever.java` |
| Hybrid RRF fusion + dense cosine embeddings | `src/main/java/com/example/app/qa/HybridDocumentRetriever.java`, `HttpEmbeddingScorer.java` |
| Abstention gate, ambiguity, spotlighting & seed eval | `src/main/java/com/example/app/qa/QaService.java` |
| Optional post-gate grounded LLM + fallback | `src/main/java/com/example/app/qa/OptionalLlmService.java` |
| REST API (`/api/ask`, `/api/evaluate`, `/api/docs`, `/api/config`) & IP rate limiter | `src/main/java/com/example/app/controller/QaController.java` |
| HTTP security headers (`CSP`, `X-Frame-Options`, `nosniff`) | `src/main/java/com/example/app/config/SecurityHeadersFilter.java` |
| Externalized thresholds & provider config | `src/main/java/com/example/app/config/QaProperties.java`, `src/main/resources/application.properties` |
| Automated unit, hybrid & API integration tests (20/20) | `src/test/java/com/example/app/qa/QaPipelineTest.java`, `QaControllerTest.java` |
| Customer Q&A UI + Demo/Debug Inspector | `frontend/src/App.jsx` |

## Key Files for Review (Top 15)
1. `SOLUTION_DESIGN.md` & `Solstice_Docs_QA_Design.pptx` — Architecture, diagrams, formulas, trade-offs, and v2 scaling
2. `src/main/java/com/example/app/qa/QaService.java`
3. `src/main/java/com/example/app/qa/HybridDocumentRetriever.java`
4. `src/main/java/com/example/app/qa/InMemoryBm25Retriever.java`
5. `src/main/java/com/example/app/qa/TextProcessor.java`
6. `src/main/java/com/example/app/qa/DocsIndex.java`
7. `src/main/java/com/example/app/qa/HttpEmbeddingScorer.java`
8. `src/main/java/com/example/app/qa/OptionalLlmService.java`
9. `src/main/java/com/example/app/controller/QaController.java`
10. `src/main/java/com/example/app/config/QaProperties.java`
11. `src/main/java/com/example/app/model/QaModels.java`
12. `src/main/resources/application.properties`
13. `src/test/java/com/example/app/qa/QaPipelineTest.java`
14. `src/test/java/com/example/app/controller/QaControllerTest.java`
15. `frontend/src/App.jsx`

## How to Run & Test
```bash
# Run all 20 unit + API integration tests
mvn test

# Build frontend + package executable JAR and run
cd frontend && npm install && npm run build && cd ..
mvn clean package
java -jar target/check-deployment-0.0.1-SNAPSHOT.jar
# Optional env vars: QA_EMBEDDING_API_KEY (Hybrid RRF), QA_LLM_API_KEY (Grounded LLM)
# Endpoints: http://localhost:8080/  |  GET /api/evaluate  |  GET /api/config
```

## Trade-offs & Known Gaps (v1)
- **Retrieval + Gate vs. Prompt Stuffing:** Scales deterministically and prevents LLM guessing on `Q-5` / tier gaps; zero-overlap paraphrases rely on the small synonym map unless `QA_EMBEDDING_API_KEY` is configured (`HYBRID_RRF`).
- **Static In-Memory Index:** Fast (`<10 ms`) and lock-free for Cloud Run v1, but lacks live CMS webhook updates; v2 swaps `DocumentRetriever` to Postgres (`tsvector` + `pgvector`) or OpenSearch.
- **No Login / RBAC in v1:** All 6 seed docs are public help articles; v2 integrates Solstice's existing SAML 2.0 SSO (`D-05`) and filters by `role` / `plan_tier` *before* retrieval.
- **Single-Turn & In-Memory Cache:** No multi-turn history in v1; FAQ cache is container-local (v2 uses Redis for cross-instance caching).
