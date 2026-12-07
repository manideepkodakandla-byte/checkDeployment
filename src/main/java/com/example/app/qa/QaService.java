package com.example.app.qa;

import com.example.app.config.QaProperties;
import com.example.app.model.QaModels.AskResponse;
import com.example.app.model.QaModels.CandidateSummary;
import com.example.app.model.QaModels.ChatTurn;
import com.example.app.model.QaModels.Citation;
import com.example.app.model.QaModels.ConfigStatusResponse;
import com.example.app.model.QaModels.DocArticle;
import com.example.app.model.QaModels.DocChunk;
import com.example.app.model.QaModels.EvalCaseResult;
import com.example.app.model.QaModels.EvaluateResponse;
import com.example.app.model.QaModels.ExampleQuestion;
import com.example.app.model.QaModels.ScoreBreakdown;
import com.example.app.model.QaModels.ScoredChunk;
import com.example.app.model.QaModels.SubQuestionResult;
import com.example.app.model.QaModels.TokenTrace;
import com.example.app.qa.HybridDocumentRetriever.RetrievalResult;
import com.example.app.qa.TextProcessor.TokenEntry;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * Orchestrates Docs Q&A evaluation: input validation, multi-part splitting,
 * retrieval via HybridDocumentRetriever (BM25 + optional embeddings RRF),
 * abstention & ambiguity gating, sentence-level extractive spotlighting,
 * and optional grounded LLM summarization.
 */
@Service
public class QaService {

    public static final String ABSTAIN_MESSAGE = "I don't have an answer for that.";

    private static final int MAX_CACHE_ENTRIES = 200;

    private record CachedAnswer(AskResponse response, long expiresAtMs) {
    }

    private final DocsIndex docsIndex;
    private final HybridDocumentRetriever retriever;
    private final OptionalLlmService llmService;
    private final QaProperties properties;
    private final Map<String, CachedAnswer> faqCache = Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedAnswer> eldest) {
                    return size() > MAX_CACHE_ENTRIES;
                }
            });

    public QaService(
            DocsIndex docsIndex,
            HybridDocumentRetriever retriever,
            OptionalLlmService llmService,
            QaProperties properties) {
        this.docsIndex = docsIndex;
        this.retriever = retriever;
        this.llmService = llmService;
        this.properties = properties;
    }

    public AskResponse ask(String rawQuestion, boolean useLlm) {
        long startNs = System.nanoTime();
        String question = validateQuestion(rawQuestion);
        String cacheKey = buildCacheKey(question, useLlm);

        long nowMs = System.currentTimeMillis();
        if (properties.getCacheTtlSeconds() > 0) {
            CachedAnswer cached = faqCache.get(cacheKey);
            if (cached != null && nowMs < cached.expiresAtMs()) {
                return withLatency(cached.response(), elapsedMs(startNs));
            }
        }

        AskResponse computed = computeAsk(question, useLlm, startNs);
        if (properties.getCacheTtlSeconds() > 0 && !computed.fallbackUsed()) {
            long expiresAt = nowMs + (properties.getCacheTtlSeconds() * 1000L);
            faqCache.put(cacheKey, new CachedAnswer(computed, expiresAt));
        }
        return computed;
    }

    /**
     * Conversational entry point used by ChatService: retrieves and enforces the
     * deterministic gate on retrievalQuery, then passes relevant previous messages
     * and full winning-article context to the grounded LLM (or extractive fallback).
     */
    public AskResponse askWithContext(
            String rawRetrievalQuery,
            String rawUserQuestion,
            List<ChatTurn> relevantHistory,
            boolean useLlm) {
        long startNs = System.nanoTime();
        String retrievalQuery = validateQuestion(rawRetrievalQuery);
        String userQuestion = validateQuestion(rawUserQuestion);
        List<ChatTurn> history = relevantHistory == null ? List.of() : relevantHistory;
        AskResponse result = evaluateSingleClause(retrievalQuery, userQuestion, history, useLlm);
        return withLatency(result, elapsedMs(startNs));
    }

    private String buildCacheKey(String question, boolean useLlm) {
        String normalized = question.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
        return normalized + "|llm=" + useLlm + "|hybrid=" + retriever.isHybridActive();
    }

    private AskResponse computeAsk(String question, boolean useLlm, long startNs) {
        List<String> clauses = TextProcessor.splitMultiPartQuestion(question);
        if (clauses.size() <= 1) {
            AskResponse single = evaluateSingleClause(question, useLlm);
            return withLatency(single, elapsedMs(startNs));
        }

        List<SubQuestionResult> subResults = new ArrayList<>(clauses.size());
        List<Citation> combinedCitations = new ArrayList<>();
        StringBuilder combinedAnswer = new StringBuilder();
        int answeredCount = 0;
        int abstainedCount = 0;

        for (String clause : clauses) {
            AskResponse sub = evaluateSingleClause(clause, useLlm);
            if ("ANSWERED".equals(sub.status())) {
                answeredCount++;
                combinedCitations.addAll(sub.citations());
            } else {
                abstainedCount++;
            }
            subResults.add(new SubQuestionResult(
                    clause,
                    sub.status(),
                    sub.answer(),
                    sub.citations(),
                    sub.confidence(),
                    sub.abstentionReason()
            ));
            if (!combinedAnswer.isEmpty()) {
                combinedAnswer.append("\n\n");
            }
            combinedAnswer.append("• ").append(clause).append(" → ").append(sub.answer());
        }

        String overallStatus;
        if (answeredCount == clauses.size()) {
            overallStatus = "ANSWERED";
        } else if (abstainedCount == clauses.size()) {
            overallStatus = "ABSTAINED";
        } else {
            overallStatus = "PARTIAL";
        }

        AskResponse primaryTrace = evaluateSingleClause(clauses.get(0), false);
        double avgConf = subResults.stream().mapToDouble(SubQuestionResult::confidence).average().orElse(0.0);

        return new AskResponse(
                overallStatus,
                question,
                overallStatus.equals("ABSTAINED") ? ABSTAIN_MESSAGE : combinedAnswer.toString(),
                null,
                List.of(),
                deduplicateCitations(combinedCitations),
                round3(avgConf),
                properties.getConfidenceThreshold(),
                properties.getCoverageThreshold(),
                primaryTrace.breakdown(),
                primaryTrace.tokenTraces(),
                primaryTrace.matchedTerms(),
                primaryTrace.unmatchedTerms(),
                overallStatus.equals("ABSTAINED") ? "None of the sub-questions met the documentation threshold." : null,
                null,
                primaryTrace.candidates(),
                subResults,
                primaryTrace.retrievalMode(),
                useLlm && llmService.isConfigured() ? "LLM_GROUNDED" : "EXTRACTIVE",
                false,
                elapsedMs(startNs)
        );
    }

    private AskResponse evaluateSingleClause(String question, boolean useLlm) {
        return evaluateSingleClause(question, question, List.of(), useLlm);
    }

    private AskResponse evaluateSingleClause(
            String question,
            String llmQuestion,
            List<ChatTurn> relevantHistory,
            boolean useLlm) {
        List<TokenEntry> analyzedTokens = TextProcessor.analyzeTokens(question);
        if (TextProcessor.isIrrelevantOrChitChat(question)) {
            return buildAbstainedResponse(
                    question,
                    analyzedTokens,
                    null,
                    List.of(),
                    "Irrelevant question: personal, weather, or conversational queries are outside Solstice Learning documentation.",
                    "GUARDRAIL"
            );
        }
        RetrievalResult retrieval = retriever.retrieveWithMode(question, 5);
        List<ScoredChunk> ranked = retrieval.chunks();
        String retrievalMode = retrieval.retrievalMode();
        List<CandidateSummary> candidateSummaries = ranked.stream().map(QaService::toCandidateSummary).toList();

        if (ranked.isEmpty()) {
            return buildAbstainedResponse(
                    question,
                    analyzedTokens,
                    null,
                    candidateSummaries,
                    "No documentation terms matched the question.",
                    retrievalMode
            );
        }

        ScoredChunk top = ranked.get(0);
        boolean passesConfidence = top.confidence() >= properties.getConfidenceThreshold();
        boolean passesCoverage = top.breakdown().coverage() >= properties.getCoverageThreshold()
                || top.breakdown().semanticScore() >= properties.getSemanticPassThreshold();
        boolean passesTier = !top.qualifierMismatch();

        if (!passesConfidence || !passesCoverage || !passesTier) {
            String reason = buildAbstentionReason(top, passesConfidence, passesCoverage);
            return buildAbstainedResponse(question, analyzedTokens, top, candidateSummaries, reason, retrievalMode);
        }

        List<ScoredChunk> distinctPassing = distinctDocsPassingGate(ranked);
        long nonStopwordCount = analyzedTokens.stream()
                .filter(t -> !t.stopword())
                .map(TokenEntry::normalized)
                .distinct()
                .count();
        if (distinctPassing.size() >= 2) {
            ScoredChunk runnerUp = distinctPassing.get(1);
            boolean closeMargin = (top.confidence() - runnerUp.confidence()) < properties.getAmbiguityMargin();
            if (closeMargin || nonStopwordCount <= 1) {
                List<Citation> disambigCitations = distinctPassing.stream()
                        .limit(3)
                        .map(sc -> toCitation(sc, extractSpotlightSentences(question, sc.chunk())))
                        .toList();
                StringBuilder msg = new StringBuilder("Multiple topics match your question — please clarify which you mean: ");
                for (int i = 0; i < disambigCitations.size(); i++) {
                    if (i > 0) {
                        msg.append(" or ");
                    }
                    Citation c = disambigCitations.get(i);
                    msg.append(c.title()).append(" (").append(c.docId()).append(")");
                }
                msg.append(".");
                return new AskResponse(
                        "AMBIGUOUS",
                        question,
                        msg.toString(),
                        top.chunk().text(),
                        List.of(),
                        disambigCitations,
                        top.confidence(),
                        properties.getConfidenceThreshold(),
                        properties.getCoverageThreshold(),
                        top.breakdown(),
                        buildTokenTraces(analyzedTokens, top),
                        top.matchedTerms(),
                        top.unmatchedTerms(),
                        null,
                        null,
                        candidateSummaries,
                        List.of(),
                        retrievalMode,
                        "EXTRACTIVE",
                        false,
                        0L
                );
            }
        }

        List<String> spotlight = relevantHistory.isEmpty()
                ? extractSpotlightSentences(question, top.chunk())
                : extractSpotlightFromSentences(question, fullArticleSentences(top.chunk().docId()));
        String extractiveAnswer = String.join(" ", spotlight);
        String finalAnswer = extractiveAnswer;
        String modeUsed = "EXTRACTIVE";
        boolean fallbackUsed = false;

        String policyNotice = TextProcessor.hasNegationOrAbsolute(question)
                ? "Policy Constraint Check: Your question includes an absolute/negation term (e.g., 'unlimited', 'never'). Review the documented limit below."
                : null;

        if (useLlm) {
            OptionalLlmService.LlmSummaryResult llmResult = relevantHistory.isEmpty()
                    ? llmService.summarizeGrounded(llmQuestion, top.chunk())
                    : llmService.summarizeChatGrounded(
                            llmQuestion,
                            relevantHistory,
                            top.chunk().title(),
                            fullArticleText(top.chunk().docId()));
            if (llmResult.summary() != null) {
                String trimmedSummary = llmResult.summary().trim();
                if (isLlmAbstention(trimmedSummary)) {
                    return buildAbstainedResponse(
                            question,
                            analyzedTokens,
                            top,
                            candidateSummaries,
                            "Retrieved documentation excerpt does not directly answer the specific question.",
                            retrievalMode
                    );
                }
                finalAnswer = trimmedSummary;
                modeUsed = "LLM_GROUNDED";
            } else {
                fallbackUsed = llmResult.fallbackUsed();
            }
        }

        Citation primaryCitation = toCitation(top, spotlight);
        return new AskResponse(
                "ANSWERED",
                question,
                finalAnswer,
                top.chunk().text(),
                spotlight,
                List.of(primaryCitation),
                top.confidence(),
                properties.getConfidenceThreshold(),
                properties.getCoverageThreshold(),
                top.breakdown(),
                buildTokenTraces(analyzedTokens, top),
                top.matchedTerms(),
                top.unmatchedTerms(),
                null,
                policyNotice,
                candidateSummaries,
                List.of(),
                retrievalMode,
                modeUsed,
                fallbackUsed,
                0L
        );
    }

    private List<ScoredChunk> distinctDocsPassingGate(List<ScoredChunk> ranked) {
        Map<String, ScoredChunk> bestByDoc = new LinkedHashMap<>();
        for (ScoredChunk sc : ranked) {
            boolean passes = sc.confidence() >= properties.getConfidenceThreshold()
                    && (sc.breakdown().coverage() >= properties.getCoverageThreshold()
                            || sc.breakdown().semanticScore() >= properties.getSemanticPassThreshold())
                    && !sc.qualifierMismatch();
            if (passes) {
                bestByDoc.putIfAbsent(sc.chunk().docId(), sc);
            }
        }
        return new ArrayList<>(bestByDoc.values());
    }

    private List<String> fullArticleSentences(String docId) {
        for (DocArticle article : docsIndex.getArticles()) {
            if (docId.equals(article.docId())) {
                return TextProcessor.splitSentences(article.content());
            }
        }
        return List.of();
    }

    private String fullArticleText(String docId) {
        for (DocArticle article : docsIndex.getArticles()) {
            if (docId.equals(article.docId())) {
                return article.content();
            }
        }
        return "";
    }

    private List<String> extractSpotlightSentences(String question, DocChunk chunk) {
        return extractSpotlightFromSentences(question, chunk.sentences());
    }

    private List<String> extractSpotlightFromSentences(String question, List<String> sentences) {
        if (sentences.size() <= 1) {
            return sentences;
        }
        Set<String> queryTerms = new LinkedHashSet<>(TextProcessor.tokenize(question));
        List<Double> scores = new ArrayList<>(sentences.size());
        double maxScore = -1.0;

        for (String sentence : sentences) {
            Set<String> sentTokens = new LinkedHashSet<>(TextProcessor.tokenize(sentence));
            double s = 0.0;
            for (String qt : queryTerms) {
                double w = TextProcessor.termWeight(qt);
                if (sentTokens.contains(qt)) {
                    s += w * 1.0;
                } else {
                    for (String syn : TextProcessor.synonymsFor(qt)) {
                        if (sentTokens.contains(syn)) {
                            s += w * 0.85;
                            break;
                        }
                    }
                }
            }
            if (sentence.matches(".*\\d+.*") && question.toLowerCase().matches(".*\\b(how long|maximum|max|limit|rate|rows|minutes|days|refund)\\b.*")) {
                s += 0.35;
            }
            scores.add(s);
            if (s > maxScore) {
                maxScore = s;
            }
        }

        if (maxScore <= 0.0) {
            return List.of(sentences.get(0));
        }

        List<String> selected = new ArrayList<>();
        for (int i = 0; i < sentences.size(); i++) {
            if (scores.get(i) >= maxScore * 0.72) {
                selected.add(sentences.get(i));
            }
        }
        if (selected.size() > 3) {
            return selected.subList(0, 3);
        }
        return selected.isEmpty() ? List.of(sentences.get(0)) : selected;
    }

    private AskResponse buildAbstainedResponse(
            String question,
            List<TokenEntry> analyzedTokens,
            ScoredChunk top,
            List<CandidateSummary> candidates,
            String reason,
            String retrievalMode) {
        ScoreBreakdown breakdown = top != null
                ? top.breakdown()
                : new ScoreBreakdown(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0);
        double confidence = top != null ? top.confidence() : 0.0;
        List<String> matched = top != null ? top.matchedTerms() : List.of();
        List<String> unmatched = top != null
                ? top.unmatchedTerms()
                : analyzedTokens.stream().filter(t -> !t.stopword()).map(TokenEntry::normalized).distinct().toList();

        return new AskResponse(
                "ABSTAINED",
                question,
                ABSTAIN_MESSAGE,
                null,
                List.of(),
                List.of(),
                confidence,
                properties.getConfidenceThreshold(),
                properties.getCoverageThreshold(),
                breakdown,
                buildTokenTraces(analyzedTokens, top),
                matched,
                unmatched,
                reason,
                null,
                candidates,
                List.of(),
                retrievalMode,
                "EXTRACTIVE",
                false,
                0L
        );
    }

    private static boolean isLlmAbstention(String summary) {
        return summary != null
                && summary.toLowerCase(Locale.ROOT).startsWith("i don't have an answer for that");
    }

    private String buildAbstentionReason(ScoredChunk top, boolean passesConfidence, boolean passesCoverage) {
        if (top.qualifierMismatch() && top.tierMismatchReason() != null) {
            return top.tierMismatchReason();
        }
        if (top.confidence() < 0.20) {
            return String.format("Irrelevant or out-of-scope query (confidence %.0f%% well below %.0f%% threshold).",
                    top.confidence() * 100, properties.getConfidenceThreshold() * 100);
        }
        List<String> reasons = new ArrayList<>();
        if (!top.unmatchedTerms().isEmpty()) {
            reasons.add("Unmatched key terms: " + String.join(", ", top.unmatchedTerms()));
        }
        if (!passesCoverage) {
            reasons.add(String.format("coverage %.0f%% below %.0f%% floor",
                    top.breakdown().coverage() * 100, properties.getCoverageThreshold() * 100));
        }
        if (!passesConfidence) {
            reasons.add(String.format("confidence %.0f%% below %.0f%% threshold",
                    top.confidence() * 100, properties.getConfidenceThreshold() * 100));
        }
        return reasons.isEmpty() ? "Insufficient documentation match." : String.join("; ", reasons) + ".";
    }

    private List<TokenTrace> buildTokenTraces(List<TokenEntry> analyzedTokens, ScoredChunk top) {
        Set<String> matched = top == null ? Set.of() : new LinkedHashSet<>(top.matchedTerms());
        Set<String> synonymOriginals = new LinkedHashSet<>();
        if (top != null) {
            for (String s : top.synonymMatchedTerms()) {
                int arrow = s.indexOf("→");
                if (arrow > 0) {
                    synonymOriginals.add(s.substring(0, arrow));
                }
            }
        }
        List<TokenTrace> traces = new ArrayList<>(analyzedTokens.size());
        for (TokenEntry e : analyzedTokens) {
            String status;
            if (e.stopword()) {
                status = "STOPWORD";
            } else if (synonymOriginals.contains(e.original())) {
                status = "SYNONYM";
            } else if (matched.contains(e.original())) {
                status = "MATCHED";
            } else {
                status = "UNMATCHED";
            }
            traces.add(new TokenTrace(e.original(), e.normalized(), status));
        }
        return traces;
    }

    public EvaluateResponse evaluateSeedQuestions() {
        List<ExampleQuestion> questions = docsIndex.getExampleQuestions();
        List<EvalCaseResult> results = new ArrayList<>(questions.size());
        int passedCount = 0;

        for (ExampleQuestion eq : questions) {
            AskResponse response = ask(eq.question(), false);
            String actualDocId = response.citations().isEmpty() ? null : response.citations().get(0).docId();
            boolean passed;
            if (eq.expectedDocId() == null) {
                passed = "ABSTAINED".equals(response.status());
            } else {
                passed = "ANSWERED".equals(response.status()) && eq.expectedDocId().equals(actualDocId);
            }
            if (passed) {
                passedCount++;
            }
            results.add(new EvalCaseResult(
                    eq.questionId(),
                    eq.question(),
                    eq.expectedDocId(),
                    actualDocId,
                    response.status(),
                    response.confidence(),
                    passed,
                    response.answer(),
                    response.latencyMs()
            ));
        }

        return new EvaluateResponse(
                questions.size(),
                passedCount,
                passedCount == questions.size(),
                results
        );
    }

    public List<DocArticle> getDocs() {
        return docsIndex.getArticles();
    }

    public List<ExampleQuestion> getExampleQuestions() {
        return docsIndex.getExampleQuestions();
    }

    public boolean isLlmConfigured() {
        return llmService.isConfigured();
    }

    public ConfigStatusResponse getConfigStatus() {
        return new ConfigStatusResponse(
                properties.getConfidenceThreshold(),
                properties.getCoverageThreshold(),
                properties.getSemanticPassThreshold(),
                properties.getAmbiguityMargin(),
                properties.getMaxQuestionChars(),
                properties.getChunkTargetChars(),
                retriever.isHybridActive(),
                properties.getEmbedding().getProvider(),
                llmService.isConfigured(),
                properties.getLlm().getProvider(),
                docsIndex.getArticles().size(),
                docsIndex.getTotalChunks()
        );
    }

    private String validateQuestion(String rawQuestion) {
        if (rawQuestion == null || rawQuestion.isBlank()) {
            throw new IllegalArgumentException("Question must not be empty.");
        }
        String trimmed = rawQuestion.trim();
        if (trimmed.length() > properties.getMaxQuestionChars()) {
            throw new IllegalArgumentException(
                    "Question exceeds maximum length of " + properties.getMaxQuestionChars() + " characters.");
        }
        return trimmed;
    }

    private static Citation toCitation(ScoredChunk sc, List<String> spotlight) {
        return new Citation(
                sc.chunk().docId(),
                sc.chunk().title(),
                sc.chunk().chunkIndex(),
                sc.chunk().text(),
                spotlight,
                sc.confidence()
        );
    }

    private static CandidateSummary toCandidateSummary(ScoredChunk sc) {
        return new CandidateSummary(
                sc.chunk().chunkId(),
                sc.chunk().docId(),
                sc.chunk().title(),
                sc.chunk().chunkIndex(),
                sc.confidence(),
                sc.breakdown().bm25Ratio(),
                sc.breakdown().coverage(),
                sc.breakdown().titleScore(),
                sc.breakdown().semanticScore(),
                sc.breakdown().rrfScore(),
                sc.qualifierMismatch(),
                sc.chunk().text()
        );
    }

    private static List<Citation> deduplicateCitations(List<Citation> citations) {
        Map<String, Citation> unique = new LinkedHashMap<>();
        for (Citation c : citations) {
            unique.putIfAbsent(c.docId() + "#" + c.chunkIndex(), c);
        }
        return new ArrayList<>(unique.values());
    }

    private static AskResponse withLatency(AskResponse r, long latencyMs) {
        return new AskResponse(
                r.status(),
                r.question(),
                r.answer(),
                r.highlightedPassage(),
                r.spotlightSentences(),
                r.citations(),
                r.confidence(),
                r.confidenceThreshold(),
                r.coverageThreshold(),
                r.breakdown(),
                r.tokenTraces(),
                r.matchedTerms(),
                r.unmatchedTerms(),
                r.abstentionReason(),
                r.policyNotice(),
                r.candidates(),
                r.subResults(),
                r.retrievalMode(),
                r.modeUsed(),
                r.fallbackUsed(),
                latencyMs
        );
    }

    private static long elapsedMs(long startNs) {
        return Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
