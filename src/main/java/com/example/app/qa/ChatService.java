package com.example.app.qa;

import com.example.app.config.QaProperties;
import com.example.app.model.QaModels.AskResponse;
import com.example.app.model.QaModels.ChatRequest;
import com.example.app.model.QaModels.ChatResponse;
import com.example.app.model.QaModels.ChatTurn;
import com.example.app.model.QaModels.Citation;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * Parallel multi-turn conversational assistant backed by the exact same
 * deterministic retrieval, abstention gate, and grounded LLM safety pipeline.
 * - Maintains conversation history during the active session.
 * - Passes relevant previous messages to the LLM for follow-up resolution.
 * - Allows natural topic switching when a new question matches another doc.
 * - Retrieves relevant documentation for every question.
 * - Clears conversation memory when the session ends.
 */
@Service
public class ChatService {

    private static final int MAX_SESSIONS = 500;
    private static final int MAX_HISTORY_TURNS = 12;
    private static final int MAX_LLM_CONTEXT_TURNS = 4;
    private static final long SESSION_TTL_MS = 30 * 60_000L;
    private static final Pattern EXPLICIT_FOLLOWUP_PRONOUN = Pattern.compile(
            "^(what\\s+about|how\\s+about|and\\s+for|and\\s+what|what\\s+if|on\\s+(starter|free|basic|hobby|pro|plus|business|growth|enterprise)|for\\s+(starter|free|basic|hobby|pro|plus|business|growth|enterprise|monthly|annual|yearly))\\b|\\b(it|its|that|this|they|them|those)\\b");

    private static final class ChatSessionState {
        String lastDocId;
        String lastDocTitle;
        String lastQuestion;
        long updatedAtMs;
        final List<ChatTurn> turns = new ArrayList<>();
    }

    private final QaService qaService;
    private final QaProperties properties;
    private final Map<String, ChatSessionState> sessions = Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, ChatSessionState> eldest) {
                    return size() > MAX_SESSIONS;
                }
            });

    public ChatService(QaService qaService, QaProperties properties) {
        this.qaService = qaService;
        this.properties = properties;
    }

    public ChatResponse chat(ChatRequest request, boolean useLlm) {
        long startNs = System.nanoTime();
        if (request == null || request.message() == null || request.message().isBlank()) {
            throw new IllegalArgumentException("Message must not be empty.");
        }
        String message = request.message().trim();
        if (message.length() > properties.getMaxQuestionChars()) {
            throw new IllegalArgumentException(
                    "Message exceeds maximum length of " + properties.getMaxQuestionChars() + " characters.");
        }

        String sessionId = (request.sessionId() == null || request.sessionId().isBlank())
                ? UUID.randomUUID().toString()
                : request.sessionId().trim();

        long nowMs = System.currentTimeMillis();
        ChatSessionState session = getOrCreateSession(sessionId, nowMs, request);

        if (TextProcessor.isGreeting(message)) {
            String greetingReply = "Hi! I'm the Solstice Docs Helper. Ask me about password resets, inviting team members, CSV exports, billing cycles, SSO, or API rate limits.";
            return buildChatResponse(
                    sessionId,
                    "GREETING",
                    greetingReply,
                    message,
                    session.lastDocId,
                    session.lastDocTitle,
                    false,
                    false,
                    List.of(),
                    1.0,
                    null,
                    null,
                    recordTurn(session, message, message, "GREETING", session.lastDocId, session.lastDocTitle, greetingReply, nowMs),
                    elapsedMs(startNs)
            );
        }

        if (TextProcessor.isIrrelevantOrChitChat(message)) {
            String irrelevantMsg = "This question is irrelevant to Solstice Learning's documentation. Please ask about product setup, password resets, team roles, CSV exports, billing, SSO, or API limits.";
            return buildChatResponse(
                    sessionId,
                    "IRRELEVANT",
                    irrelevantMsg,
                    message,
                    session.lastDocId,
                    session.lastDocTitle,
                    false,
                    true,
                    List.of(),
                    0.0,
                    "Irrelevant or conversational query outside Solstice Learning documentation.",
                    null,
                    recordTurn(session, message, message, "IRRELEVANT", null, null, irrelevantMsg, nowMs),
                    elapsedMs(startNs)
            );
        }

        String activeTitle = session.lastDocTitle;
        String lastQuestion = session.lastQuestion;
        boolean hasContext = activeTitle != null && !activeTitle.isBlank();
        boolean explicitFollowUp = EXPLICIT_FOLLOWUP_PRONOUN.matcher(message.toLowerCase(Locale.ROOT)).find();

        String retrievalQuery = message;
        String userQuestionForLlm = message;
        boolean usedContext = false;
        AskResponse qa = null;

        // 1. Natural topic-switching check: if the message doesn't rely on follow-up pronouns
        //    and directly matches a documentation article (or triggers a qualifier mismatch) on its own,
        //    let the user switch topics seamlessly.
        if (!hasContext || !explicitFollowUp) {
            AskResponse standaloneProbe = qaService.ask(message, false);
            if ("ANSWERED".equals(standaloneProbe.status()) || isQualifierRejection(standaloneProbe)) {
                qa = useLlm
                        ? qaService.askWithContext(message, message, List.of(), true)
                        : standaloneProbe;
            }
        }

        // 2. Follow-up / underspecified query: combine with active topic context and pass
        //    relevant previous conversation turns to the LLM for reference resolution.
        if (qa == null) {
            if (hasContext && (explicitFollowUp || TextProcessor.looksLikeFollowUp(message))) {
                String contextualQuery = buildContextualQuery(activeTitle, lastQuestion, message);
                List<ChatTurn> relevantHistory = selectRelevantHistory(session, activeTitle);
                AskResponse contextualResult = qaService.askWithContext(contextualQuery, message, relevantHistory, useLlm);

                if ("ANSWERED".equals(contextualResult.status())
                        || "AMBIGUOUS".equals(contextualResult.status())
                        || explicitFollowUp
                        || isQualifierRejection(contextualResult)) {
                    qa = contextualResult;
                    retrievalQuery = contextualQuery;
                    userQuestionForLlm = message;
                    usedContext = true;
                }
            }
            if (qa == null) {
                List<ChatTurn> relevantHistory = hasContext ? selectRelevantHistory(session, activeTitle) : List.of();
                qa = qaService.askWithContext(message, message, relevantHistory, useLlm);
            }
        }

        if ("ABSTAINED".equals(qa.status()) && qa.confidence() < 0.20 && !isQualifierRejection(qa)) {
            String irrelevantMsg = "I don't have an answer for that — this appears irrelevant or outside Solstice Learning's documentation.";
            return buildChatResponse(
                    sessionId,
                    "IRRELEVANT",
                    irrelevantMsg,
                    retrievalQuery,
                    session.lastDocId,
                    session.lastDocTitle,
                    usedContext,
                    true,
                    List.of(),
                    qa.confidence(),
                    qa.abstentionReason(),
                    null,
                    recordTurn(session, message, retrievalQuery, "IRRELEVANT", null, null, irrelevantMsg, nowMs),
                    elapsedMs(startNs)
            );
        }

        if ("ANSWERED".equals(qa.status()) && !qa.citations().isEmpty()) {
            Citation primary = qa.citations().get(0);
            synchronized (session) {
                session.lastDocId = primary.docId();
                session.lastDocTitle = primary.title();
                session.lastQuestion = userQuestionForLlm.equals(message) && usedContext && !explicitFollowUp
                        ? retrievalQuery
                        : (usedContext ? retrievalQuery : message);
                session.updatedAtMs = nowMs;
            }
        }

        List<ChatTurn> history = recordTurn(
                session,
                message,
                retrievalQuery,
                qa.status(),
                qa.citations().isEmpty() ? null : qa.citations().get(0).docId(),
                qa.citations().isEmpty() ? null : qa.citations().get(0).title(),
                qa.answer(),
                nowMs
        );

        return buildChatResponse(
                sessionId,
                qa.status(),
                qa.answer(),
                retrievalQuery,
                session.lastDocId,
                session.lastDocTitle,
                usedContext,
                false,
                qa.citations(),
                qa.confidence(),
                qa.abstentionReason(),
                qa.policyNotice(),
                history,
                elapsedMs(startNs)
        );
    }

    public void clearSession(String sessionId) {
        if (sessionId != null && !sessionId.isBlank()) {
            sessions.remove(sessionId.trim());
        }
    }

    List<ChatTurn> selectRelevantHistory(ChatSessionState session, String activeTitle) {
        List<ChatTurn> snapshot;
        synchronized (session) {
            snapshot = new ArrayList<>(session.turns);
        }
        List<ChatTurn> filtered = new ArrayList<>();
        for (int i = snapshot.size() - 1; i >= 0 && filtered.size() < MAX_LLM_CONTEXT_TURNS; i--) {
            ChatTurn turn = snapshot.get(i);
            if (!"ANSWERED".equals(turn.status()) && !"AMBIGUOUS".equals(turn.status())) {
                continue;
            }
            if (activeTitle != null && turn.docTitle() != null && !activeTitle.equals(turn.docTitle())) {
                // Stop pulling older turns once we cross back into a different topic.
                break;
            }
            filtered.add(turn);
        }
        Collections.reverse(filtered);
        return filtered;
    }

    private ChatSessionState getOrCreateSession(String sessionId, long nowMs, ChatRequest request) {
        ChatSessionState existing = sessions.get(sessionId);
        if (existing != null && (nowMs - existing.updatedAtMs) < SESSION_TTL_MS) {
            existing.updatedAtMs = nowMs;
            seedFallbackContextIfEmpty(existing, request);
            return existing;
        }
        ChatSessionState created = new ChatSessionState();
        created.updatedAtMs = nowMs;
        seedFallbackContextIfEmpty(created, request);
        sessions.put(sessionId, created);
        return created;
    }

    private static void seedFallbackContextIfEmpty(ChatSessionState session, ChatRequest request) {
        if ((session.lastDocTitle == null || session.lastDocTitle.isBlank())
                && request.contextDocTitle() != null && !request.contextDocTitle().isBlank()) {
            session.lastDocTitle = request.contextDocTitle().trim();
            session.lastQuestion = request.contextQuestion();
        }
        if (session.turns.isEmpty() && request.history() != null && !request.history().isEmpty()) {
            int start = Math.max(0, request.history().size() - MAX_HISTORY_TURNS);
            session.turns.addAll(request.history().subList(start, request.history().size()));
        }
    }

    private List<ChatTurn> recordTurn(
            ChatSessionState session,
            String question,
            String resolvedQuestion,
            String status,
            String docId,
            String docTitle,
            String answer,
            long nowMs) {
        synchronized (session) {
            session.updatedAtMs = nowMs;
            session.turns.add(new ChatTurn(question, resolvedQuestion, status, docId, docTitle, answer, nowMs));
            if (session.turns.size() > MAX_HISTORY_TURNS) {
                session.turns.remove(0);
            }
            return List.copyOf(session.turns);
        }
    }

    private static String buildContextualQuery(String activeTitle, String lastQuestion, String message) {
        if (lastQuestion != null && !lastQuestion.isBlank()) {
            var newTiers = TextProcessor.extractPlanTiersFromText(message);
            var oldTiers = TextProcessor.extractPlanTiersFromText(lastQuestion);
            if (newTiers.size() == 1 && !oldTiers.isEmpty()) {
                String replacement = newTiers.iterator().next();
                String updated = lastQuestion;
                for (String oldTier : oldTiers) {
                    updated = updated.replaceAll("(?i)\\b" + Pattern.quote(oldTier) + "\\b", replacement);
                }
                return updated;
            }
            var newCadences = TextProcessor.extractBillingCadencesFromText(message);
            var oldCadences = TextProcessor.extractBillingCadencesFromText(lastQuestion);
            if (newCadences.size() == 1 && !oldCadences.isEmpty()) {
                String replacement = newCadences.iterator().next();
                String updated = lastQuestion;
                for (String oldCadence : oldCadences) {
                    updated = updated.replaceAll("(?i)\\b" + Pattern.quote(oldCadence) + "\\b", replacement);
                }
                return updated;
            }
        }
        return activeTitle + ": " + message;
    }

    private static boolean isQualifierRejection(AskResponse qa) {
        return qa.abstentionReason() != null
                && qa.abstentionReason().toLowerCase(Locale.ROOT).contains("query specifies");
    }

    private static ChatResponse buildChatResponse(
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
        return new ChatResponse(
                sessionId,
                status,
                answer,
                resolvedQuestion,
                activeDocId,
                activeDocTitle,
                usedContext,
                irrelevant,
                citations,
                confidence,
                abstentionReason,
                policyNotice,
                history,
                latencyMs
        );
    }

    private static long elapsedMs(long startNs) {
        return Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
    }
}
