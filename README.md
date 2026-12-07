# Solstice Learning — Docs Q&A Assistant (Case Study 5)

Full-stack Docs Q&A assistant built with **Java 21**, **Spring Boot 3.5**, and **React + Vite**, packaged as a single executable JAR for **Google Cloud Run** via Cloud Buildpacks (`project.toml`).

See [SOLUTION_DESIGN.md](SOLUTION_DESIGN.md) for the complete problem restatement, starter-kit audit, confidence/abstention math, trade-offs, and scalability architecture.

---

## Features Implemented (v1)

- **Sentence-Aware Chunking & Inverted Index (`DocsIndex`):** Indexes all 6 articles in `src/main/resources/data/docs.json` at startup without truncating short docs (`D-02`, `D-05`) or trailing limits (`Q-2`, `Q-3`, `Q-4`).
- **Enhanced BM25 + Hybrid Embedding Retriever (`InMemoryBm25Retriever` & `HybridDocumentRetriever`):**
  - Stopword filtering, lightweight suffix stemming, domain synonym expansion, and title match boosting.
  - Pluggable `HttpEmbeddingScorer` (`gemini-embedding-001` via `batchEmbedContents` or OpenAI/Azure `/v1/embeddings`) fused with BM25 via **Reciprocal Rank Fusion (RRF)** (`HYBRID_RRF`) when `QA_EMBEDDING_API_KEY` (or `QA_LLM_API_KEY`) is set, with automatic deterministic fallback to `LEXICAL_BM25` when unconfigured or on timeout.
  - Query-ideal BM25 normalization + weighted query-term coverage (brand terms downweighted) + Plan/Tier qualifier guard (`Starter` vs `Growth`/`Enterprise`, `monthly` vs `annual`).
  - Honest abstention (`"I don't have an answer for that."`) when confidence (`< 0.48`), coverage (`< 0.50`, unless semantic cosine $\ge 0.72$), or plan-tier checks fail.
  - Negation/absolute policy notice (*"unlimited rows"*), narrow-margin/single-term ambiguity disambiguation, and multi-part clause splitting.
- **Optional Grounded LLM Rewrite (`OptionalLlmService`):** Automatically summarizes the winning chunk in plain English *only after* the abstention gate passes whenever `QA_LLM_API_KEY` is configured, with `1.5s` connect / `3s` read timeouts and automatic fallback to deterministic extractive answers when unconfigured or on error.
- **Security & Quota Guardrails:** `SecurityHeadersFilter` (`CSP`, `nosniff`, `DENY`), `60 req/min` per-IP rate limiting (`HTTP 429`) on `POST /api/ask`, bounded LRU/TTL FAQ response cache (`<1 ms` on repeats), and `<admin_question>` prompt-injection delimiters in LLM mode.
- **Interactive React UI & Live Evaluator:** Clean customer-facing Q&A interface with highlighted source passages and Knowledge Base browser by default, plus a **Demo / Debug** toggle, collapsible Retrieval & Confidence Inspector, adversarial test checks, and live `5/5` Seed Eval runner for technical walkthroughs.

---

## API Endpoints

- `GET /api/health` — Service health check (`{"status":"ok","timestamp":"..."}`)
- `POST /api/ask` — Body: `{"question":"..."}` (optional `"useLlm": true|false`; defaults to enabled when `QA_LLM_API_KEY` is set)
- `GET /api/docs` — Returns the 6 indexed documentation articles
- `GET /api/questions` — Returns the 5 seed questions (`example_questions.json`)
- `GET /api/evaluate` — Runs `Q-1`–`Q-5` end-to-end and reports pass/fail
- `GET /api/config` — Returns active thresholds, chunk count, and LLM readiness

---

## Run Locally

### 1. Build Frontend + Package & Run Single Executable JAR
```bash
cd frontend
npm install
npm run build
cd ..

mvn clean package
java -jar target/check-deployment-0.0.1-SNAPSHOT.jar
```
- Open UI: http://localhost:8080/
- Run seed eval: `curl http://localhost:8080/api/evaluate`

### 2. Optional Environment Overrides
```bash
export QA_CONFIDENCE_THRESHOLD=0.48
export QA_COVERAGE_THRESHOLD=0.50
export QA_SEMANTIC_PASS_THRESHOLD=0.72
export QA_AMBIGUITY_MARGIN=0.08
export QA_EMBEDDING_ENABLED=true
export QA_EMBEDDING_PROVIDER=gemini    # or openai / azure
export QA_EMBEDDING_API_KEY=<key>      # optional; defaults to QA_LLM_API_KEY or BM25-only if unset
export QA_LLM_PROVIDER=gemini          # or openai / azure
export QA_LLM_API_KEY=<your-api-key>   # optional; falls back to extractive mode if unset
export QA_LLM_TIMEOUT_MS=3000
```

### 3. Hot-Reload Development Mode
Terminal 1 (Backend on `:8080`):
```bash
mvn spring-boot:run
```
Terminal 2 (Frontend on `:5173`, proxies `/api/*` to `:8080`):
```bash
cd frontend
npm install
npm run dev
```

---

## Deploy to Google Cloud Run (Cloud Shell + Buildpacks)

```bash
git add .
git commit -m "Implement Solstice Docs Q&A Assistant"
git push origin main
```
Then in Google Cloud Shell:
```bash
git pull origin main
gcloud run deploy fde-check \
  --source . \
  --region asia-south1 \
  --allow-unauthenticated
```

---

## Known Limitations & Next Steps

1. **Lexical fallback when no embedding key is set:** Without `QA_EMBEDDING_API_KEY` (or `QA_LLM_API_KEY`), retrieval runs in deterministic `LEXICAL_BM25` mode (BM25 + stemming + domain synonyms); zero-overlap paraphrases outside the synonym map may abstain until an embedding API key is configured to activate `HYBRID_RRF`.
2. **Static startup corpus:** Loads `docs.json` from classpath at startup; live CMS webhooks and external index storage (`Postgres tsvector + pgvector` or `OpenSearch`) are scoped for v2 beyond ~5,000 docs.
3. **Stateless single-turn Q&A:** Each query is evaluated independently without multi-turn conversation history or user/tenant authentication (SSO/JWT + pre-retrieval RBAC scoped for v2).
4. **Per-instance FAQ cache & rate limiter:** In-memory cache and rate limits run per Cloud Run container; multi-instance coordination via Redis/Cloud Armor is scoped for v2.
