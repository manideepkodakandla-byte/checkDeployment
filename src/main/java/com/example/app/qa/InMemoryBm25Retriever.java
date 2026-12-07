package com.example.app.qa;

import com.example.app.model.QaModels.DocChunk;
import com.example.app.model.QaModels.ScoreBreakdown;
import com.example.app.model.QaModels.ScoredChunk;
import com.example.app.qa.DocsIndex.Posting;
import com.example.app.qa.TextProcessor.TokenEntry;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Deterministic BM25 retriever with query-ideal normalization, weighted
 * meaningful-term coverage, domain synonym fallback, title matching, and
 * plan/tier qualifier guards.
 */
@Component
public class InMemoryBm25Retriever implements DocumentRetriever {

    private static final double K1 = 1.2;
    private static final double B = 0.75;
    private static final double SYNONYM_WEIGHT = 0.85;

    private final DocsIndex index;

    public InMemoryBm25Retriever(DocsIndex index) {
        this.index = index;
    }

    @Override
    public List<ScoredChunk> retrieve(String query, int topK) {
        List<ScoredChunk> scored = scoreCandidateChunks(query, false);
        return scored.size() <= topK ? scored : scored.subList(0, topK);
    }

    /**
     * Scores all indexed chunks so hybrid RRF fusion can combine semantic hits
     * even when a chunk has zero lexical term overlap with the query.
     */
    public List<ScoredChunk> retrieveAllChunks(String query) {
        return scoreCandidateChunks(query, true);
    }

    private List<ScoredChunk> scoreCandidateChunks(String query, boolean includeZeroOverlap) {
        List<TokenEntry> analyzed = TextProcessor.analyzeTokens(query);
        Map<String, String> queryTermOriginals = deduplicateNonStopwordsWithOriginal(analyzed);
        List<String> queryTerms = List.copyOf(queryTermOriginals.keySet());
        if (queryTerms.isEmpty()) {
            return List.of();
        }

        Set<String> queryTiers = TextProcessor.extractPlanTiers(analyzed);
        Set<String> queryCadences = TextProcessor.extractBillingCadences(analyzed);
        Set<String> queryFormats = TextProcessor.extractExportFormatsFromText(query);
        Set<String> queryProtocols = TextProcessor.extractAuthProtocolsFromText(query);

        List<DocChunk> allChunks = index.getChunks();
        Set<Integer> candidatePositions = new HashSet<>();
        if (includeZeroOverlap) {
            for (int pos = 0; pos < allChunks.size(); pos++) {
                candidatePositions.add(pos);
            }
        } else {
            Map<String, List<Posting>> postingsMap = index.getInvertedIndex();
            for (String term : queryTerms) {
                for (Posting p : postingsMap.getOrDefault(term, List.of())) {
                    candidatePositions.add(p.chunkPosition());
                }
                for (String syn : TextProcessor.synonymsFor(term)) {
                    for (Posting p : postingsMap.getOrDefault(syn, List.of())) {
                        candidatePositions.add(p.chunkPosition());
                    }
                }
            }
            for (int pos = 0; pos < allChunks.size(); pos++) {
                if (matchesAny(queryTerms, allChunks.get(pos).titleTokens())) {
                    candidatePositions.add(pos);
                }
            }
        }

        double idealBm25 = computeIdealBm25(queryTerms);
        List<ScoredChunk> scored = new ArrayList<>(candidatePositions.size());
        for (int pos : candidatePositions) {
            scored.add(scoreChunk(
                    allChunks.get(pos),
                    queryTerms,
                    queryTermOriginals,
                    queryTiers,
                    queryCadences,
                    queryFormats,
                    queryProtocols,
                    idealBm25));
        }

        scored.sort(Comparator.comparingDouble(ScoredChunk::confidence).reversed()
                .thenComparingInt(sc -> sc.chunk().chunkIndex())
                .thenComparingDouble(sc -> -sc.breakdown().bm25Raw()));
        return scored;
    }

    private ScoredChunk scoreChunk(
            DocChunk chunk,
            List<String> queryTerms,
            Map<String, String> queryTermOriginals,
            Set<String> queryTiers,
            Set<String> queryCadences,
            Set<String> queryFormats,
            Set<String> queryProtocols,
            double idealBm25) {
        Map<String, Integer> bodyTf = TextProcessor.termFrequencies(chunk.tokens());
        Set<String> titleSet = new HashSet<>(chunk.titleTokens());

        double bm25Raw = 0.0;
        double coveredWeight = 0.0;
        double totalWeight = 0.0;
        double titleMatchedWeight = 0.0;

        List<String> matchedTerms = new ArrayList<>();
        List<String> synonymMatchedTerms = new ArrayList<>();
        List<String> unmatchedTerms = new ArrayList<>();

        int docLen = Math.max(1, chunk.tokens().size());
        double avgLen = Math.max(1.0, index.getAvgChunkLength());

        for (String term : queryTerms) {
            double weight = TextProcessor.termWeight(term);
            totalWeight += weight;

            int tfBody = bodyTf.getOrDefault(term, 0);
            boolean inTitle = titleSet.contains(term);

            if (tfBody > 0 || inTitle) {
                double effectiveTf = tfBody + (inTitle ? 2.0 : 0.0);
                bm25Raw += weight * bm25Contribution(idf(term), effectiveTf, docLen, avgLen);
                coveredWeight += weight;
                if (inTitle) {
                    titleMatchedWeight += weight;
                }
                matchedTerms.add(queryTermOriginals.getOrDefault(term, term));
            } else {
                String matchedSyn = findBestSynonymInChunk(term, bodyTf, titleSet);
                if (matchedSyn != null) {
                    int synBodyTf = bodyTf.getOrDefault(matchedSyn, 0);
                    boolean synInTitle = titleSet.contains(matchedSyn);
                    double effectiveTf = synBodyTf + (synInTitle ? 1.5 : 0.0);
                    bm25Raw += weight * SYNONYM_WEIGHT * bm25Contribution(idf(matchedSyn), effectiveTf, docLen, avgLen);
                    coveredWeight += weight * SYNONYM_WEIGHT;
                    if (synInTitle) {
                        titleMatchedWeight += weight * SYNONYM_WEIGHT;
                    }
                    String originalTerm = queryTermOriginals.getOrDefault(term, term);
                    synonymMatchedTerms.add(originalTerm + "→" + matchedSyn);
                    matchedTerms.add(originalTerm);
                } else {
                    unmatchedTerms.add(queryTermOriginals.getOrDefault(term, term));
                }
            }
        }

        double bm25Ratio = idealBm25 <= 0.0 ? 0.0 : Math.min(1.0, bm25Raw / idealBm25);
        double coverage = totalWeight <= 0.0 ? 0.0 : Math.min(1.0, coveredWeight / totalWeight);
        double titleScore = totalWeight <= 0.0 ? 0.0 : Math.min(1.0, titleMatchedWeight / totalWeight);

        TierCheckResult tierCheck = checkTierQualifiers(chunk, queryTiers, queryCadences, queryFormats, queryProtocols);
        double qualifierFactor = tierCheck.mismatch() ? 0.25 : 1.0;

        double confidence = (0.55 * bm25Ratio + 0.30 * coverage + 0.15 * titleScore) * qualifierFactor;
        ScoreBreakdown breakdown = new ScoreBreakdown(
                round3(bm25Raw),
                round3(bm25Ratio),
                round3(coverage),
                round3(titleScore),
                0.0,
                0.0,
                qualifierFactor
        );

        return new ScoredChunk(
                chunk,
                round3(confidence),
                breakdown,
                tierCheck.mismatch(),
                tierCheck.reason(),
                matchedTerms,
                synonymMatchedTerms,
                unmatchedTerms
        );
    }

    private record TierCheckResult(boolean mismatch, String reason) {
    }

    private TierCheckResult checkTierQualifiers(
            DocChunk chunk,
            Set<String> queryTiers,
            Set<String> queryCadences,
            Set<String> queryFormats,
            Set<String> queryProtocols) {
        String combined = chunk.text() + " " + chunk.title();
        TierCheckResult tierRes = checkQualifierGroup(
                queryTiers, TextProcessor.extractPlanTiersFromText(combined), "plan");
        if (tierRes.mismatch()) {
            return tierRes;
        }
        TierCheckResult cadenceRes = checkQualifierGroup(
                queryCadences, TextProcessor.extractBillingCadencesFromText(combined), "billing cadence");
        if (cadenceRes.mismatch()) {
            return cadenceRes;
        }
        TierCheckResult formatRes = checkQualifierGroup(
                queryFormats, TextProcessor.extractExportFormatsFromText(combined), "format");
        if (formatRes.mismatch()) {
            return formatRes;
        }
        return checkQualifierGroup(
                queryProtocols, TextProcessor.extractAuthProtocolsFromText(combined), "protocol");
    }

    private static TierCheckResult checkQualifierGroup(
            Set<String> queried, Set<String> documented, String label) {
        if (!queried.isEmpty() && !documented.isEmpty()) {
            for (String q : queried) {
                if (!documented.contains(q)) {
                    return new TierCheckResult(
                            true,
                            "Query specifies '" + q + "' " + label + ", while documentation only covers: "
                                    + String.join(", ", documented) + "."
                    );
                }
            }
        }
        return new TierCheckResult(false, null);
    }

    private double computeIdealBm25(List<String> queryTerms) {
        double avgLen = Math.max(1.0, index.getAvgChunkLength());
        double ideal = 0.0;
        for (String term : queryTerms) {
            double weight = TextProcessor.termWeight(term);
            ideal += weight * bm25Contribution(idf(term), 1.5, avgLen, avgLen);
        }
        return ideal;
    }

    private double idf(String term) {
        int n = Math.max(1, index.getTotalChunks());
        int df = index.getDocumentFrequency(term);
        return Math.log(1.0 + (n - df + 0.5) / (df + 0.5));
    }

    private static double bm25Contribution(double idf, double tf, double docLen, double avgLen) {
        if (tf <= 0.0) {
            return 0.0;
        }
        double denom = tf + K1 * (1.0 - B + B * (docLen / avgLen));
        return idf * ((tf * (K1 + 1.0)) / denom);
    }

    private static String findBestSynonymInChunk(
            String term, Map<String, Integer> bodyTf, Set<String> titleSet) {
        for (String syn : TextProcessor.synonymsFor(term)) {
            if (bodyTf.containsKey(syn) || titleSet.contains(syn)) {
                return syn;
            }
        }
        return null;
    }

    private static boolean matchesAny(List<String> queryTerms, List<String> titleTokens) {
        Set<String> titleSet = new HashSet<>(titleTokens);
        for (String term : queryTerms) {
            if (titleSet.contains(term)) {
                return true;
            }
            for (String syn : TextProcessor.synonymsFor(term)) {
                if (titleSet.contains(syn)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Map<String, String> deduplicateNonStopwordsWithOriginal(List<TokenEntry> entries) {
        Map<String, String> unique = new LinkedHashMap<>();
        for (TokenEntry entry : entries) {
            if (!entry.stopword()) {
                unique.putIfAbsent(entry.normalized(), entry.original());
            }
        }
        return Map.copyOf(unique);
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
