package com.example.app.qa;

import com.example.app.config.QaProperties;
import com.example.app.model.QaModels.AskResponse;
import com.example.app.model.QaModels.ChatRequest;
import com.example.app.model.QaModels.ChatResponse;
import com.example.app.model.QaModels.ChatTurn;
import com.example.app.model.QaModels.DocChunk;
import com.example.app.model.QaModels.EvaluateResponse;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
class QaPipelineTest {

    @Autowired
    private DocsIndex docsIndex;

    @Autowired
    private InMemoryBm25Retriever bm25Retriever;

    @Autowired
    private QaProperties qaProperties;

    @Autowired
    private OptionalLlmService llmService;

    @Autowired
    private QaService qaService;

    @Autowired
    private ChatService chatService;

    @Autowired
    private HybridDocumentRetriever hybridDocumentRetriever;

    @Test
    void allSixDocsAreIndexedWithoutDroppingShortDocsOrTrailingFacts() {
        assertEquals(6, docsIndex.getArticles().size());
        List<DocChunk> chunks = docsIndex.getChunks();

        // D-02 and D-05 were <400 chars and dropped by starter docs_qa_utils.py
        assertTrue(chunks.stream().anyMatch(c -> "D-02".equals(c.docId())));
        assertTrue(chunks.stream().anyMatch(c -> "D-05".equals(c.docId())));

        // Trailing sentences dropped by // 400 in docs_qa_utils.py must be present
        assertTrue(chunks.stream().anyMatch(c -> "D-01".equals(c.docId()) && c.text().contains("15 minutes")));
        assertTrue(chunks.stream().anyMatch(c -> "D-03".equals(c.docId()) && c.text().contains("10,000 rows")));
        assertTrue(chunks.stream().anyMatch(c -> "D-06".equals(c.docId()) && c.text().contains("60 requests per minute")));
    }

    @Test
    void seedEvaluationPassesAllFiveQuestions() {
        EvaluateResponse eval = qaService.evaluateSeedQuestions();
        assertEquals(5, eval.total());
        assertEquals(5, eval.passed(), "Expected all 5 seed questions to pass: " + eval.results());
        assertTrue(eval.allPassed());
    }

    @Test
    void q1SpotlightsResetInstructionsAndQ2SpotlightsExpirySentence() {
        AskResponse q1 = qaService.ask("How do I reset my password?", false);
        assertEquals("ANSWERED", q1.status());
        assertEquals("D-01", q1.citations().get(0).docId());
        assertTrue(q1.answer().contains("Forgot password?"));

        AskResponse q2 = qaService.ask("How long do I have to use a password reset link before it expires?", false);
        assertEquals("ANSWERED", q2.status());
        assertEquals("D-01", q2.citations().get(0).docId());
        assertTrue(q2.answer().contains("15 minutes"));
    }

    @Test
    void q3MatchesMaximumSynonymAndSpotlightsCsvRowCap() {
        AskResponse res = qaService.ask("What's the maximum number of rows I can export to CSV?", false);
        assertEquals("ANSWERED", res.status());
        assertEquals("D-03", res.citations().get(0).docId());
        assertTrue(res.answer().contains("10,000 rows"));
    }

    @Test
    void q5SalesforceAbstainsCleanly() {
        AskResponse res = qaService.ask("Can I connect Solstice to Salesforce?", false);
        assertEquals("ABSTAINED", res.status());
        assertEquals(QaService.ABSTAIN_MESSAGE, res.answer());
        assertTrue(res.citations().isEmpty());
        assertTrue(res.unmatchedTerms().contains("salesforce"));
        assertTrue(res.breakdown().coverage() < 0.15, "Brand term 'solstice' should stay downweighted: " + res.breakdown());
    }

    @Test
    void planTierMismatchAbstainsInsteadOfReturningWrongPlan() {
        AskResponse starterApi = qaService.ask("What are the API rate limits for the Starter plan?", false);
        assertEquals("ABSTAINED", starterApi.status());
        assertNotNull(starterApi.abstentionReason());
        assertTrue(starterApi.abstentionReason().toLowerCase().contains("starter"));

        AskResponse growthSso = qaService.ask("Does the Growth plan support SAML SSO?", false);
        assertEquals("ABSTAINED", growthSso.status());
    }

    @Test
    void negationAbsoluteTriggersPolicyConstraintNotice() {
        AskResponse res = qaService.ask("Can I export unlimited rows to CSV?", false);
        assertEquals("ANSWERED", res.status());
        assertEquals("D-03", res.citations().get(0).docId());
        assertNotNull(res.policyNotice());
        assertTrue(res.answer().contains("10,000 rows"));
    }

    @Test
    void ambiguousUnderspecifiedQueryReturnsDisambiguation() {
        AskResponse res = qaService.ask("What is the limit?", false);
        assertEquals("AMBIGUOUS", res.status());
        assertTrue(res.citations().size() >= 2);
    }

    @Test
    void multiPartQueryAnswersCoveredPartAndAbstainsUncoveredPart() {
        AskResponse res = qaService.ask("How do I reset my password and connect to Salesforce?", false);
        assertEquals("PARTIAL", res.status());
        assertEquals(2, res.subResults().size());
        assertEquals("ANSWERED", res.subResults().get(0).status());
        assertEquals("ABSTAINED", res.subResults().get(1).status());
    }

    @Test
    void optionalLlmWithoutKeyFallsBackGracefully() {
        AskResponse res = qaService.ask("How do I invite team members?", true);
        assertEquals("ANSWERED", res.status());
        assertEquals("D-02", res.citations().get(0).docId());
        assertEquals("EXTRACTIVE", res.modeUsed());
        assertTrue(res.fallbackUsed());
        assertFalse(res.answer().isBlank());
    }

    @Test
    void rejectsEmptyAndOversizedQuestions() {
        assertThrows(IllegalArgumentException.class, () -> qaService.ask("   ", false));
        String huge = "a ".repeat(300);
        assertThrows(IllegalArgumentException.class, () -> qaService.ask(huge, false));
    }

    @Test
    void hybridRrfLiftsZeroKeywordParaphraseWhileStillBlockingOutOfScopeAndTierMismatch() {
        EmbeddingScorer stubEmbeddings = new EmbeddingScorer() {
            @Override
            public boolean isConfigured() {
                return true;
            }

            @Override
            public Map<String, Double> scoreChunks(String query, List<DocChunk> chunks) {
                Map<String, Double> scores = new HashMap<>();
                String lower = query.toLowerCase();
                for (DocChunk c : chunks) {
                    if (lower.contains("person") && "D-02".equals(c.docId())) {
                        scores.put(c.chunkId(), 0.84);
                    } else if (lower.contains("salesforce") && "D-06".equals(c.docId())) {
                        scores.put(c.chunkId(), 0.42);
                    } else if (lower.contains("starter") && "D-06".equals(c.docId())) {
                        scores.put(c.chunkId(), 0.88);
                    } else {
                        scores.put(c.chunkId(), 0.15);
                    }
                }
                return scores;
            }
        };

        HybridDocumentRetriever hybridRetriever = new HybridDocumentRetriever(
                docsIndex, bm25Retriever, stubEmbeddings, qaProperties);
        QaService hybridService = new QaService(docsIndex, hybridRetriever, llmService, qaProperties);

        // 1. Zero-keyword paraphrase ("provision access for another person") lifts D-02 via RRF + semantic score
        AskResponse paraphrase = hybridService.ask("How do I provision access for another person?", false);
        assertEquals("HYBRID_RRF", paraphrase.retrievalMode());
        assertEquals("ANSWERED", paraphrase.status());
        assertEquals("D-02", paraphrase.citations().get(0).docId());
        assertEquals(0.0, paraphrase.breakdown().bm25Ratio(), 1e-6);
        assertTrue(paraphrase.breakdown().semanticScore() >= 0.80);

        // 2. Out-of-scope Salesforce still abstains in HYBRID_RRF
        AskResponse salesforce = hybridService.ask("Can I connect Solstice to Salesforce?", false);
        assertEquals("HYBRID_RRF", salesforce.retrievalMode());
        assertEquals("ABSTAINED", salesforce.status());

        // 3. Tier mismatch (Starter vs Growth/Enterprise) still abstains even with high embedding similarity
        AskResponse starter = hybridService.ask("What are the API rate limits for the Starter plan?", false);
        assertEquals("HYBRID_RRF", starter.retrievalMode());
        assertEquals("ABSTAINED", starter.status());
    }

    @Test
    void cosineSimilarityComputesExpectedValues() {
        assertEquals(1.0, HttpEmbeddingScorer.cosineSimilarity(new float[]{1f, 0f}, new float[]{2f, 0f}), 1e-6);
        assertEquals(0.0, HttpEmbeddingScorer.cosineSimilarity(new float[]{1f, 0f}, new float[]{0f, 1f}), 1e-6);
    }

    @Test
    void coversAllSixDocsIncludingD02D04D05AndTrickyAdversarialCases() {
        org.junit.jupiter.api.Assertions.assertAll(
                () -> {
                    AskResponse roles = qaService.ask("What roles can I assign to a new team member?", false);
                    assertEquals("ANSWERED", roles.status(), "D-02 roles failed: " + roles);
                    assertEquals("D-02", roles.citations().get(0).docId());
                },
                () -> {
                    AskResponse coworker = qaService.ask("How do I add a coworker?", false);
                    assertEquals("ANSWERED", coworker.status(), "D-02 coworker synonym failed: " + coworker);
                    assertEquals("D-02", coworker.citations().get(0).docId());
                },
                () -> {
                    AskResponse invoices = qaService.ask("When are invoices emailed?", false);
                    assertEquals("ANSWERED", invoices.status(), "D-04 invoices failed: " + invoices);
                    assertEquals("D-04", invoices.citations().get(0).docId());
                    assertTrue(invoices.answer().contains("3 days"));
                },
                () -> {
                    AskResponse monthlyRefund = qaService.ask("Can I get a refund on a monthly plan?", false);
                    assertEquals("ABSTAINED", monthlyRefund.status(), "Monthly refund should abstain: " + monthlyRefund);
                },
                () -> {
                    AskResponse sso = qaService.ask("How do I set up SSO?", false);
                    assertEquals("ANSWERED", sso.status(), "D-05 SSO failed: " + sso);
                    assertEquals("D-05", sso.citations().get(0).docId());
                },
                () -> {
                    AskResponse pagination = qaService.ask("How does API pagination work?", false);
                    assertEquals("ANSWERED", pagination.status(), "D-06 pagination failed: " + pagination);
                    assertEquals("D-06", pagination.citations().get(0).docId());
                    assertTrue(pagination.answer().contains("next_cursor"));
                },
                () -> {
                    AskResponse pdfExport = qaService.ask("Can I export reports as PDF?", false);
                    assertEquals("ABSTAINED", pdfExport.status(), "PDF export trap should abstain: " + pdfExport);
                },
                () -> {
                    AskResponse deleteAccount = qaService.ask("How do I delete my account?", false);
                    assertEquals("ABSTAINED", deleteAccount.status(), "Delete account trap should abstain: " + deleteAccount);
                },
                () -> {
                    AskResponse slack = qaService.ask("Does Solstice integrate with Slack?", false);
                    assertEquals("ABSTAINED", slack.status(), "Slack trap should abstain: " + slack);
                },
                () -> {
                    AskResponse mobile = qaService.ask("Do you have a mobile app?", false);
                    assertEquals("ABSTAINED", mobile.status(), "Mobile app trap should abstain: " + mobile);
                },
                () -> {
                    AskResponse oidc = qaService.ask("Does Solstice support OIDC for SSO?", false);
                    assertEquals("ABSTAINED", oidc.status(), "OIDC protocol trap should abstain: " + oidc);
                }
        );
    }

    @Test
    void faqCacheReturnsConsistentAnswerOnRepeatedQuery() {
        AskResponse first = qaService.ask("How do I set up SSO?", false);
        AskResponse second = qaService.ask("  how do I   set up SSO? ", false);
        assertEquals(first.status(), second.status());
        assertEquals(first.answer(), second.answer());
        assertEquals(first.citations(), second.citations());
    }

    @Test
    void irrelevantWeatherPersonalAndSecretQueriesAreBlockedImmediately() {
        for (String q : List.of("What is my name?", "How is the weather today?", "What is my password?", "Tell me a joke")) {
            AskResponse res = qaService.ask(q, false);
            assertEquals("ABSTAINED", res.status(), "Should abstain on irrelevant query: " + q);
            assertEquals(QaService.ABSTAIN_MESSAGE, res.answer());
            assertEquals(0.0, res.confidence(), 1e-6);
            assertTrue(res.abstentionReason().toLowerCase().contains("irrelevant"));
        }
    }

    @Test
    void llmAbstentionReplyMapsToAbstainedInsteadOfAnswered() {
        OptionalLlmService abstainingLlm = new OptionalLlmService(qaProperties, new com.fasterxml.jackson.databind.ObjectMapper()) {
            @Override
            public LlmSummaryResult summarizeGrounded(String question, DocChunk winningChunk) {
                return new LlmSummaryResult(QaService.ABSTAIN_MESSAGE, false, null);
            }
        };
        QaService serviceWithAbstainingLlm = new QaService(docsIndex, hybridDocumentRetriever, abstainingLlm, qaProperties);
        AskResponse res = serviceWithAbstainingLlm.ask(
                "How long do I have to use a password reset link before it expires what is my password", true);
        assertEquals("ABSTAINED", res.status());
        assertEquals(QaService.ABSTAIN_MESSAGE, res.answer());
        assertTrue(res.citations().isEmpty());
    }

    @Test
    void parallelChatServiceSavesContextAndRejectsIrrelevantFollowUps() {
        ChatResponse turn1 = chatService.chat(
                new ChatRequest(null, "What are the API rate limits for the Growth plan?", null, null, null, false), false);
        assertEquals("ANSWERED", turn1.status());
        assertEquals("API Rate Limits", turn1.activeDocTitle());
        String sid = turn1.sessionId();

        // Follow-up uses saved context ("API Rate Limits")
        ChatResponse turn2 = chatService.chat(
                new ChatRequest(sid, "What about Enterprise?", null, null, null, false), false);
        assertEquals("ANSWERED", turn2.status());
        assertTrue(turn2.usedContext());
        assertEquals("D-06", turn2.activeDocId());
        assertTrue(turn2.answer().contains("Enterprise"), "Expected Enterprise in turn2 answer, got: " + turn2);

        // Follow-up on unsupported Starter tier still safely abstains
        ChatResponse turn3 = chatService.chat(
                new ChatRequest(sid, "What about Starter?", null, null, null, false), false);
        assertEquals("ABSTAINED", turn3.status());
        assertTrue(turn3.usedContext());

        // Natural topic switch to CSV export succeeds without mixing API limits
        ChatResponse topicSwitch = chatService.chat(
                new ChatRequest(sid, "CSV export?", null, null, null, false), false);
        assertEquals("ANSWERED", topicSwitch.status());
        assertEquals("D-03", topicSwitch.activeDocId());
        assertEquals("Exporting Reports to CSV", topicSwitch.activeDocTitle());

        // Irrelevant question is rejected as IRRELEVANT without leaking context
        ChatResponse turn4 = chatService.chat(
                new ChatRequest(sid, "How is the weather?", null, null, null, false), false);
        assertEquals("IRRELEVANT", turn4.status());
        assertTrue(turn4.irrelevant());
        assertFalse(turn4.usedContext());

        chatService.clearSession(sid);
    }

    @Test
    void chatPassesRelevantHistoryAndFullArticleToLlmForFollowUpPronouns() {
        List<String> capturedUserPrompts = new ArrayList<>();
        OptionalLlmService capturingLlm = new OptionalLlmService(qaProperties, new com.fasterxml.jackson.databind.ObjectMapper()) {
            @Override
            public LlmSummaryResult summarizeGrounded(String question, DocChunk winningChunk) {
                return new LlmSummaryResult(
                        "Click 'Forgot password?' on the login screen to get a reset link and set an 8+ character password.",
                        false,
                        null);
            }

            @Override
            public LlmSummaryResult summarizeChatGrounded(
                    String question, List<ChatTurn> relevantHistory, String docTitle, String docExcerpt) {
                capturedUserPrompts.add(question + "|" + relevantHistory.size() + "|" + docExcerpt);
                if (question.toLowerCase().contains("find")) {
                    return new LlmSummaryResult("Click 'Forgot password?' on the login screen, or check your spam folder for the reset email.", false, null);
                }
                if (question.toLowerCase().contains("how long")) {
                    return new LlmSummaryResult("Your new password must be at least 8 characters long, and reset links expire after 15 minutes.", false, null);
                }
                return new LlmSummaryResult(QaService.ABSTAIN_MESSAGE, false, null);
            }
        };
        QaService qaWithHistoryLlm = new QaService(docsIndex, hybridDocumentRetriever, capturingLlm, qaProperties);
        ChatService chatWithHistoryLlm = new ChatService(qaWithHistoryLlm, qaProperties);

        ChatResponse t1 = chatWithHistoryLlm.chat(
                new ChatRequest(null, "How do I reset my password?", null, null, null, true), true);
        assertEquals("ANSWERED", t1.status());
        String sid = t1.sessionId();

        // Irrelevant turn should NOT pollute relevant history passed to LLM
        ChatResponse irrelevantTurn = chatWithHistoryLlm.chat(
                new ChatRequest(sid, "What is my name?", null, null, null, true), true);
        assertEquals("IRRELEVANT", irrelevantTurn.status());

        ChatResponse t2 = chatWithHistoryLlm.chat(
                new ChatRequest(sid, "where can I find it", null, null, null, true), true);
        assertEquals("ANSWERED", t2.status());
        assertTrue(t2.usedContext());
        assertTrue(t2.answer().contains("Forgot password?"));

        ChatResponse t3 = chatWithHistoryLlm.chat(
                new ChatRequest(sid, "how long it should be", null, null, null, true), true);
        assertEquals("ANSWERED", t3.status());
        assertTrue(t3.usedContext());
        assertTrue(t3.answer().contains("15 minutes"));

        assertEquals(2, capturedUserPrompts.size());
        // History passed to LLM should contain only the relevant answered turns (excluding "What is my name?")
        assertTrue(capturedUserPrompts.get(0).startsWith("where can I find it|1|"));
        assertTrue(capturedUserPrompts.get(0).contains("15 minutes")); // Full D-01 article available
        assertTrue(capturedUserPrompts.get(1).startsWith("how long it should be|2|"));
    }
}
