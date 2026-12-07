# Solution Design — Solstice Learning Docs Q&A Assistant (Case Study 5)

## 1. Problem Restatement & v1 Acceptance Criteria

Solstice Learning's support team receives repetitive admin questions (password resets, CSV export limits, billing cycles, API rate limits) whose answers already exist in documentation. Admins do not want to dig through multiple help pages, so they need a plain-English Q&A assistant that returns exact, verifiable answers pulled from Solstice's docs.

**Primary success criterion:** Zero hallucination. As Elena Torres (Head of Support) emphasized, when documentation does not cover a question, the system **must abstain** (*"I don't have an answer for that."*) rather than guessing.

### v1 Success Targets
- **Seed accuracy:** 4/4 correct document + sentence retrieval on `Q-1`–`Q-4`.
- **Safe abstention:** 100% abstention on out-of-scope queries (`Q-5`: Salesforce) and tier near-misses (e.g., asking for Starter API limits when only Growth/Enterprise are documented).
- **Directness:** Return the exact answering sentence(s) + highlighted source passage and citation (not just a document link).
- **Predictable speed:** Sub-50 ms retrieval in deterministic default mode.

---

## 2. Audit of Provided Starter Kit (`starter_kit/docs_qa_utils.py`)

Inspecting `docs_qa_utils.py` against `docs.json` and `example_questions.json` revealed four critical failure modes in the baseline helpers:

1. **Silent content truncation (`len(text) // 400`):** Integer floor division discards any remainder under 400 characters.
   - Short articles (`D-02` at 229 chars, `D-05` at 244 chars) yield **0 chunks** and become unsearchable.
   - Longer articles (`D-01`, `D-03`, `D-06`) lose their trailing sentences — which contain the exact answers to **Q-2** (15-minute expiry), **Q-3** (10,000-row CSV cap), and **Q-4** (60 req/min Growth rate limit).
2. **Boundary-blind slicing:** Fixed 400-character slices cut mid-word and mid-sentence with zero overlap.
3. **Naive Jaccard overlap (`keyword_overlap_score`):** No stopword removal, stemming, or IDF weighting. On **Q-5** (*"Can I connect Solstice to Salesforce?"*), shared generic words plus `"Solstice"` (present in `D-06`) create misleading non-zero scores.
4. **No abstention gate:** `find_best_chunks` always returns top chunks regardless of relevance.

---

## 3. Assumptions & System Constraints

### Assumptions
- **Corpus profile (v1):** Structured English JSON articles (`docs.json`, ~200–700 chars each, scaling up to ~1,000–5,000 docs in memory).
- **Update cadence:** Documentation changes on product/help-center releases rather than continuous per-second writes.
- **Uniform visibility:** All help articles are non-sensitive and accessible to any querying admin (no per-tenant/RBAC document filtering in v1).
- **Precision over recall:** False negatives (abstaining on heavily paraphrased queries) are strongly preferred over false positives (confident wrong answers).

### System Constraints
- **Zero-hallucination bar:** Uncovered or tier-mismatched queries must never be answered by guessing.
- **Stateless single-container footprint:** Runs as a single Java 21 + Spring Boot + React executable JAR on **Google Cloud Run** (`PORT` env var) with no external database or vector-store infrastructure.
- **No mandatory external AI dependency:** Core Q&A must function deterministically with predictable latency and zero failure risk if an LLM key is absent, slow, or rate-limited.
- **Auditability:** Every answer must cite its `doc_id`, article title, and exact source passage, and expose why it passed or abstained.

---

## 4. Proposed Architecture & Design

```
React (Vite) UI  ──▶  POST /api/ask  ──▶  Spring Boot Q&A Service
                                             ├── 1. Startup Indexer (Sentence chunks + Inverted Index)
                                             ├── 2. DocumentRetriever Interface (Ports & Adapters)
                                             │       └── @Primary HybridDocumentRetriever
                                             │             ├── InMemoryBm25Retriever (Stemming, Synonyms, Title Boost)
                                             │             └── Optional HttpEmbeddingScorer (gemini-embedding-001 via RRF)
                                             ├── 3. Confidence, Coverage, Tier & Margin Gate
                                             │       ├── Fail ──▶ "I don't have an answer for that." + reason
                                             │       ├── Narrow Margin ──▶ Disambiguation candidates
                                             │       └── Pass ──▶ Sentence-Level Extractive Answer + Citation
                                             └── 4. Optional Grounded LLM Rewrite (auto-enabled when QA_LLM_API_KEY is set, falls back to #3)
```

### 4.1 Sentence-Aware Chunking & Sentence Extraction
- Split each article on sentence boundaries while preserving `doc_id`, `title`, and `chunk_index`.
- Group 2–3 sentences up to ~350–450 chars with a **1-sentence overlap**, always emitting the trailing remainder (short articles like `D-02` and `D-05` remain intact as 1 chunk).
- **Extractive Answer Spotlight:** Once a chunk wins, score individual sentences inside it against the query so the UI surfaces the exact answering sentence(s) (e.g., *"Important limit: CSV exports are capped at 10,000 rows."*) above the full highlighted passage.

### 4.2 Enhanced BM25 Retrieval (Fixing Vanilla BM25's Blind Spot)
Standard BM25 sums *only over query terms present in a document*. For `Q-5` (*"Can I connect Solstice to Salesforce?"*), `"salesforce"` and `"connect"` have `df = 0`, so vanilla BM25 ignores them and gives `D-06` a high score solely because `"Solstice"` appears in `D-06` (`df = 1` = max IDF).

To fix this deterministically in Java (using an in-memory inverted index):
- **Tokenization:** Lowercase, strip punctuation/contractions cleanly, remove English stopwords, apply lightweight suffix stemming (`expires`/`expired` $\rightarrow$ `expire`, `rows` $\rightarrow$ `row`, `limits` $\rightarrow$ `limit`).
- **Small Domain Synonym Map:** Map common admin phrasing (`maximum/max` $\rightarrow$ `limit/cap`, `add` $\rightarrow$ `invite`, `coworker/colleague` $\rightarrow$ `member`, `card` $\rightarrow$ `payment`) at slightly lower match weight (`0.85` vs `1.0` for exact/stemmed hits).
- **Title Boost:** Weight matching query terms found in `title` (`2.0x`–`2.5x`) to cleanly separate topics.

#### Implemented Hybrid Retrieval (`HybridDocumentRetriever` — Zero Rewrite)
BM25 is **not** throwaway v1 code—it remains the permanent lexical half of hybrid search. `QaService` calls `DocumentRetriever`, backed by `@Primary` `HybridDocumentRetriever`:
- **No embedding key (`LEXICAL_BM25`):** Runs deterministic `InMemoryBm25Retriever` (<5 ms, zero external calls).
- **Embedding key set (`HYBRID_RRF`):** `HttpEmbeddingScorer` batch-embeds and caches chunk vectors once (`gemini-embedding-001` via `:batchEmbedContents` or OpenAI/Azure), scores the query via cosine similarity, and fuses BM25 + semantic rankings using **Reciprocal Rank Fusion (RRF)**:
  $$\text{RRF}(c) = \frac{1}{60 + \text{rank}_{\text{BM25}}(c)} + \frac{1}{60 + \text{rank}_{\text{vec}}(c)}$$
  RRF avoids raw scale mismatches between unbounded BM25 and bounded cosine similarity, falls back automatically to `LEXICAL_BM25` on embedding error/timeout, and passes candidates into the **exact same** Abstention & Qualifier Gate below.

### 4.3 Confidence Score, Abstention Gate & Edge-Case Guards
Let $Q^*$ be the normalized, stopword-filtered query tokens, with specificity weights $w(t) = 0.15$ for ambient/brand terms (`solstice`, `platform`) and $w(t) = 1.00$ for domain terms:

1. **Query-Ideal BM25 Ratio** $\in [0, 1]$: $\text{BM25}_{\text{ratio}} = \frac{\text{BM25}(Q^*, c)}{\text{BM25}_{\text{ideal}}(Q^*)}$, where $\text{BM25}_{\text{ideal}}(Q^*)$ assumes *all* query terms (including zero-DF terms at smoothed max IDF) match an average chunk. Missing terms like `"salesforce"` pull this ratio sharply down.
2. **Weighted Query-Term Coverage** $\in [0, 1]$:
   $$\text{Coverage}(Q^*, c) = \frac{\sum_{t \in Q^*} w(t) \cdot \text{match}(t, c \cup \text{title}_d)}{\sum_{t \in Q^*} w(t)}$$
   On `Q-5`, only `solstice` matches $\rightarrow$ `0.15 / 2.15 = 0.07`.
3. **Title Match Score** $\in [0, 1]$: Weighted fraction of $Q^*$ matching `title_d`.
4. **Tier, Format & Protocol Qualifier Guard (`QualifierFactor`):** If $Q^*$ names a plan tier (`starter`, `growth`, `enterprise`), billing cadence (`monthly`, `annual`), export format (`csv`, `pdf`, `xlsx`), or auth protocol (`saml`, `oidc`, `oauth`) absent from chunk $c$ while $c$ specifies competing options (e.g., *"Starter plan API limits"*, *"Export reports as PDF"*, *"OIDC for SSO"*), set `QualifierMismatch = true`, apply `QualifierFactor = 0.25` (otherwise `1.0`), and abstain with a clear gap reason.

$$\text{Confidence}(Q^*, c) = \left(0.55 \cdot \text{BM25}_{\text{ratio}} + 0.30 \cdot \text{Coverage} + 0.15 \cdot \text{TitleScore}\right) \times \text{QualifierFactor}$$

**Abstention Gate (must pass ALL three):**
- $\text{Confidence}(Q^*, c) \ge 0.48$, **AND** ($\text{Coverage}(Q^*, c) \ge 0.50$ **OR** $\text{SemanticScore}(Q, c) \ge 0.72$), **AND** `QualifierMismatch == false`.
  *(Empirical note: on live `gemini-embedding-001` runs, `Q-5` Salesforce scored `0.69` cosine against `D-06`, so keeping `semanticPassThreshold = 0.72` prevents false positives.)*
- **Negation / Absolute Flag:** Queries containing `unlimited`, `never`, `no limit`, or `without` surface a `"Policy Constraint Check"` notice alongside the exact quoted sentence (and in optional LLM mode, allow explicit refutation).
- **Ambiguity Margin Check:** If multiple distinct docs pass the gate with `top1 - top2 < 0.08` (e.g., *"What is the limit?"* matching `D-03` and `D-06`), return disambiguation candidates rather than guessing one.
- **Multi-Part Query Handling:** Queries containing multiple questions (split on `?`, or `and` when both halves have $\ge 2$ meaningful tokens) are evaluated independently per clause so covered parts return cited answers (`D-01`) while uncovered parts (`Salesforce`) explicitly abstain rather than diluting coverage.

### 4.4 Optional Grounded LLM Rewrite (Automatic When Configured)
- **No LLM Key Configured (Extractive Default):** Sentence-level extractive answer + highlighted source excerpt + citation. Zero hallucination risk.
- **When `QA_LLM_API_KEY` Is Configured (`LLM_GROUNDED`):** Invoked **automatically by default** (unless `useLlm: false` is explicitly passed to `/api/ask`) and **only after** the abstention gate passes. Receives *only* the winning chunk(s) wrapped in `<doc_excerpt>` / `<admin_question>` XML delimiters with strict instructions to summarize in 1–2 plain-English sentences using only provided facts (`gemini-3.5-flash-lite` with `thinkingLevel: minimal` / OpenAI `gpt-4o-mini` / Azure). On timeout (`3s` read / `1.5s` connect), missing key, HTTP 429, or 5xx error, it falls back seamlessly to the deterministic extractive answer (`fallbackUsed: true`).

### 4.5 Thresholds, Timeouts & Guardrails (Configurable via Env / `application.properties`)
All magic numbers are externalized as configuration properties so support/ops can tune precision vs. recall without code changes:

| Parameter | Default | Env Override | Rationale |
| :--- | :--- | :--- | :--- |
| **Confidence threshold** | `0.48` | `QA_CONFIDENCE_THRESHOLD` | Sits cleanly between answerable seed queries (`~0.67–1.00`) and out-of-scope misses (`~0.04–0.20` on `Q-5`), leaving headroom for valid variations. |
| **Coverage floor** | `0.50` | `QA_COVERAGE_THRESHOLD` | Prevents single-term coincidences from passing when most non-brand query keywords are absent. |
| **Semantic pass threshold** | `0.72` | `QA_SEMANTIC_PASS_THRESHOLD` | Allows strong semantic paraphrases to pass while blocking `Q-5` (*Salesforce*), which scored `0.69` on `gemini-embedding-001`. |
| **Ambiguity margin** | `0.08` | `QA_AMBIGUITY_MARGIN` | Triggers disambiguation when two distinct articles tie closely above threshold. |
| **Max question length** | `500 chars` | `QA_MAX_QUESTION_CHARS` | Rejects empty (`400`) or oversized queries before scoring to bound CPU/latency. |
| **Per-IP rate limit** | `60 req/min` | `QA_RATE_LIMIT_PER_MINUTE` | Prevents spam or runaway scripts from exhausting external AI quota (`HTTP 429`). |
| **FAQ cache TTL** | `600 s` (max `200`) | `QA_CACHE_TTL_SECONDS` | Serves repeated normalized queries in `<1 ms` without calling external APIs again. |
| **Embedding / LLM timeouts** | `1500 ms` / `3000 ms` | `QA_EMBEDDING_TIMEOUT_MS`, `QA_LLM_TIMEOUT_MS` | Guarantees Cloud Run responses stay fast via automatic fallback to `LEXICAL_BM25` / `EXTRACTIVE`. |
| **Chunk target / overlap** | `400 chars` / `1 sentence` | `QA_CHUNK_TARGET_CHARS` | Balances focused retrieval against complete sentence context; never drops short docs or trailing sentences. |

### 4.6 API Contract & Demo Observability
- `POST /api/ask` `{ question, useLlm? }` (`useLlm` defaults to `qaService.isLlmConfigured()` when omitted) $\rightarrow$ `{ status: "ANSWERED" | "ABSTAINED" | "AMBIGUOUS" | "PARTIAL", question, answer, highlightedPassage, spotlightSentences[], citations[], confidence, confidenceThreshold, coverageThreshold, breakdown: { bm25Raw, bm25Ratio, coverage, titleScore, semanticScore, rrfScore, qualifierFactor }, tokenTraces[], matchedTerms[], unmatchedTerms[], abstentionReason, policyNotice, candidates[], subResults[], retrievalMode, modeUsed, fallbackUsed, latencyMs }`
- `GET /api/docs` — Returns the 6 indexed articles for inspection.
- `GET /api/questions` — Returns the 5 seed questions for 1-click UI testing.
- `GET /api/evaluate` — Runs `Q-1`–`Q-5` end-to-end and returns pass/fail against `expected_doc_id`.
- `GET /api/config` — Returns active threshold config, index counts, and whether optional embedding/LLM keys are configured (without exposing secrets).

**React UI:** Clean customer-first Q&A card (direct answer, highlighted source passage, popular question pills, and calm abstention state for Elena), paired with a **Demo / Debug** header toggle and a collapsed-by-default **Retrieval & Confidence Inspector** (confidence gauge vs. threshold, color-coded token trace, candidate chunk scores, adversarial test chips, and live 5/5 eval runner) for technical reviews.

---

## 5. Key Trade-offs Considered

| Decision | Chosen Approach (v1) | Alternative Rejected | Trade-off & Rationale |
| :--- | :--- | :--- | :--- |
| **Retrieval vs. Prompt Stuffing** | Chunked BM25 retrieval + deterministic gate | Stuffing all 6 docs into an LLM prompt | Full-corpus stuffing fails to scale past ~50–100 docs, costs tokens per query, and still risks LLM guessing on `Q-5` / tier gaps; retrieval + gate stays $O(\text{postings})$ and enforces abstention mathematically. |
| **Answer Presentation** | Sentence-level extractive spotlight + citation (optional LLM rewrite) | Doc-link only, or mandatory LLM generation | Directly answers plain-English queries without forcing admins to read full pages, while avoiding hallucination or LLM failure modes. |
| **Chunking** | Sentence-aware (~2–3 sentences, 1-sentence overlap) | Fixed 400-char slicing | Eliminates dropped short docs (`D-02`, `D-05`) and lost trailing limits (`Q-2`, `Q-3`, `Q-4`), and keeps passages readable. |
| **Retrieval** | `DocumentRetriever` interface with BM25 + stemming/synonyms + coverage & tier guards (RRF embedding plug-in ready) | Dense embeddings only, or tightly coupled storage | Sub-10 ms, zero infra cost, deterministic, and strong on exact product tokens (`CSV`, `10,000`, `Growth`). Plugs in `EmbeddingScorer` via RRF or external stores later with zero rewrite of gate/API/UI. |
| **Storage** | In-memory inverted index behind `DocumentRetriever` | External DB / search cluster in v1 | Simplifies stateless Cloud Run deployment for 6–5,000 docs; adapter swaps cleanly to `Postgres/OpenSearch` beyond that without changing Q&A logic. |

---

## 6. Scalability Analysis & Future Work (v2)

### What Scales Today in v1
- **Query concurrency (QPS):** The in-memory inverted index is immutable/read-only after startup and all scoring state is request-local (`AtomicReference` if ever reloaded; `AbortController` in the UI for rapid back-to-back submits), so simultaneous requests never contend on locks and Cloud Run scales horizontally from `0` to `N` instances.
- **Moderate corpus growth (~1,000–5,000 docs):** When lexical-only (`LEXICAL_BM25`), `HybridDocumentRetriever` calls `InMemoryBm25Retriever.retrieve()` directly via inverted-index posting lists (`O(postings)`). When `HYBRID_RRF` is active, it scores the small v1 corpus (`12` chunks) so zero-overlap semantic hits can enter RRF, and a bounded LRU/TTL FAQ cache serves repeated queries in `<1 ms`; memory stays under tens of megabytes.
- **LLM cost/quota protection:** Because the deterministic gate runs *before* optional LLM synthesis, out-of-scope queries never consume external LLM tokens.

### How This Architecture Scales Without Rewriting v1
1. **Large corpora (>10,000–50,000 docs / multi-GB):** Loading all text + index into every Cloud Run container's JVM heap increases memory footprint and cold-start time.
   - *Evolution (same `DocumentRetriever` contract):* Keep BM25 + Abstention Gate logic unchanged and swap only the storage adapter to **Postgres (`tsvector` + `pgvector`)** or **OpenSearch**, keeping Cloud Run containers thin and stateless.
2. **Frequent live doc edits / multi-tenant isolation:** Startup loading from `docs.json` cannot reflect real-time CMS edits across running instances without a reload/redeploy, and lacks tenant filtering.
   - *Evolution:* Event-driven ingestion (CMS webhook $\rightarrow$ background indexer) with tenant/plan metadata filters (`Starter`, `Growth`, `Enterprise`).
3. **LLM throughput & repeated FAQ load:** Under heavy traffic, calling an external LLM per query adds 500–2000 ms latency and risks rate limits.
   - *Evolution:* Add normalized **FAQ response caching** (Redis/Caffeine — ideal since admins ask the same top questions repeatedly) and keep deterministic extractive fallback on timeout.
4. **Semantic recall & reranking at scale:** Keep `HybridDocumentRetriever` (BM25 + HNSW embeddings via RRF) fed by top-K posting/ANN pruning, add an optional cross-encoder reranker or OOV proper-noun guard, and run an automated 50–100 query eval harness to tune thresholds continuously.

---

## 7. v1 Verification Plan (Before Demo)
- **Unit & Integration tests (`20/20` passing):** Verify `D-02` and `D-05` are indexed, trailing facts of `D-01`/`D-03`/`D-06` are preserved, `/api/evaluate` scores `5/5` (`Q-1`–`Q-4` answered, `Q-5` abstained), security headers (`CSP`, `nosniff`, `DENY`), per-IP rate limiting (`429`), FAQ caching, and adversarial checks (`Starter` plan, `monthly` refund, `PDF` export, `OIDC` SSO, `delete account`, `Slack`, `mobile app`, negation, ambiguity, multi-part, and `HYBRID_RRF` stub lift) pass.
