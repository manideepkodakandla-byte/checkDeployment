package com.example.app.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * Domain DTOs for documentation articles, chunks, queries, and API responses.
 */
public final class QaModels {

    private QaModels() {
    }

    public record DocsFile(List<DocArticle> docs) {
    }

    public record QuestionsFile(@JsonProperty("example_questions") List<ExampleQuestion> exampleQuestions) {
    }

    public record DocArticle(
            @JsonProperty("doc_id") String docId,
            String title,
            String content) {
    }

    public record ExampleQuestion(
            @JsonProperty("question_id") String questionId,
            String question,
            @JsonProperty("expected_doc_id") String expectedDocId,
            String note) {
    }

    public record DocChunk(
            String chunkId,
            String docId,
            String title,
            int chunkIndex,
            String text,
            List<String> sentences,
            List<String> tokens,
            List<String> titleTokens) {
    }

    public record ScoreBreakdown(
            double bm25Raw,
            double bm25Ratio,
            double coverage,
            double titleScore,
            double semanticScore,
            double rrfScore,
            double qualifierFactor) {
    }

    public record ScoredChunk(
            DocChunk chunk,
            double confidence,
            ScoreBreakdown breakdown,
            boolean qualifierMismatch,
            String tierMismatchReason,
            List<String> matchedTerms,
            List<String> synonymMatchedTerms,
            List<String> unmatchedTerms) {
    }

    public record Citation(
            String docId,
            String title,
            int chunkIndex,
            String excerpt,
            List<String> spotlightSentences,
            double confidence) {
    }

    public record CandidateSummary(
            String chunkId,
            String docId,
            String title,
            int chunkIndex,
            double confidence,
            double bm25Ratio,
            double coverage,
            double titleScore,
            double semanticScore,
            double rrfScore,
            boolean qualifierMismatch,
            String excerpt) {
    }

    public record TokenTrace(
            String original,
            String normalized,
            String status) {
    }

    public record SubQuestionResult(
            String subQuestion,
            String status,
            String answer,
            List<Citation> citations,
            double confidence,
            String abstentionReason) {
    }

    public record AskRequest(String question, Boolean useLlm) {
    }

    public record AskResponse(
            String status,
            String question,
            String answer,
            String highlightedPassage,
            List<String> spotlightSentences,
            List<Citation> citations,
            double confidence,
            double confidenceThreshold,
            double coverageThreshold,
            ScoreBreakdown breakdown,
            List<TokenTrace> tokenTraces,
            List<String> matchedTerms,
            List<String> unmatchedTerms,
            String abstentionReason,
            String policyNotice,
            List<CandidateSummary> candidates,
            List<SubQuestionResult> subResults,
            String retrievalMode,
            String modeUsed,
            boolean fallbackUsed,
            long latencyMs) {
    }

    public record EvalCaseResult(
            String questionId,
            String question,
            String expectedDocId,
            String actualDocId,
            String status,
            double confidence,
            boolean passed,
            String answerPreview,
            long latencyMs) {
    }

    public record EvaluateResponse(
            int total,
            int passed,
            boolean allPassed,
            List<EvalCaseResult> results) {
    }

    public record ConfigStatusResponse(
            double confidenceThreshold,
            double coverageThreshold,
            double semanticPassThreshold,
            double ambiguityMargin,
            int maxQuestionChars,
            int chunkTargetChars,
            boolean embeddingConfigured,
            String embeddingProvider,
            boolean llmConfigured,
            String llmProvider,
            int docCount,
            int chunkCount) {
    }

    public record ChatTurn(
            String question,
            String resolvedQuestion,
            String status,
            String docId,
            String docTitle,
            String answer,
            long timestampMs) {
    }

    public record ChatRequest(
            String sessionId,
            String message,
            String contextDocTitle,
            String contextQuestion,
            List<ChatTurn> history,
            Boolean useLlm) {
    }

    public record ChatResponse(
            String sessionId,
            String status,
            String answer,
            String resolvedQuestion,
            String activeDocId,
            String activeDocTitle,
            boolean usedContext,
            boolean irrelevant,
            List<Citation> citations,
            double confidence,
            String abstentionReason,
            String policyNotice,
            List<ChatTurn> history,
            long latencyMs) {
    }
}
