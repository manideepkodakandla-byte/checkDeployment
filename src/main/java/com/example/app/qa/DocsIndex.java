package com.example.app.qa;

import com.example.app.config.QaProperties;
import com.example.app.model.QaModels.DocArticle;
import com.example.app.model.QaModels.DocChunk;
import com.example.app.model.QaModels.DocsFile;
import com.example.app.model.QaModels.ExampleQuestion;
import com.example.app.model.QaModels.QuestionsFile;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Component;

/**
 * Loads seed documentation and example questions at startup, performs
 * sentence-aware chunking with overlap (never dropping short docs or tails),
 * and builds an immutable in-memory inverted index for BM25 retrieval.
 */
@Component
public class DocsIndex {

    public record Posting(int chunkPosition, int termFrequency) {
    }

    private final List<DocArticle> articles;
    private final List<ExampleQuestion> exampleQuestions;
    private final List<DocChunk> chunks;
    private final Map<String, List<Posting>> invertedIndex;
    private final Map<String, Integer> documentFrequency;
    private final double avgChunkLength;

    public DocsIndex(QaProperties properties, ObjectMapper objectMapper, ResourceLoader resourceLoader)
            throws IOException {
        this.articles = loadArticles(properties.getDocsResource(), objectMapper, resourceLoader);
        this.exampleQuestions = loadQuestions(properties.getQuestionsResource(), objectMapper, resourceLoader);
        this.chunks = Collections.unmodifiableList(chunkAllArticles(this.articles, properties.getChunkTargetChars()));

        Map<String, List<Posting>> postings = new HashMap<>();
        Map<String, Integer> df = new HashMap<>();
        int totalLength = 0;

        for (int pos = 0; pos < chunks.size(); pos++) {
            DocChunk chunk = chunks.get(pos);
            totalLength += chunk.tokens().size();
            Map<String, Integer> tfMap = TextProcessor.termFrequencies(chunk.tokens());
            for (Map.Entry<String, Integer> entry : tfMap.entrySet()) {
                postings.computeIfAbsent(entry.getKey(), ignored -> new ArrayList<>())
                        .add(new Posting(pos, entry.getValue()));
            }
            Set<String> uniqueTokens = new HashSet<>(chunk.tokens());
            uniqueTokens.addAll(chunk.titleTokens());
            for (String token : uniqueTokens) {
                df.merge(token, 1, Integer::sum);
            }
        }

        Map<String, List<Posting>> frozenPostings = new HashMap<>(postings.size());
        for (Map.Entry<String, List<Posting>> entry : postings.entrySet()) {
            frozenPostings.put(entry.getKey(), Collections.unmodifiableList(entry.getValue()));
        }

        this.invertedIndex = Collections.unmodifiableMap(frozenPostings);
        this.documentFrequency = Collections.unmodifiableMap(df);
        this.avgChunkLength = chunks.isEmpty() ? 1.0 : (double) totalLength / chunks.size();
    }

    private static List<DocArticle> loadArticles(
            String location, ObjectMapper objectMapper, ResourceLoader resourceLoader) throws IOException {
        Resource resource = resourceLoader.getResource(location);
        try (InputStream in = resource.getInputStream()) {
            DocsFile docsFile = objectMapper.readValue(in, DocsFile.class);
            return docsFile.docs() == null ? List.of() : List.copyOf(docsFile.docs());
        }
    }

    private static List<ExampleQuestion> loadQuestions(
            String location, ObjectMapper objectMapper, ResourceLoader resourceLoader) throws IOException {
        Resource resource = resourceLoader.getResource(location);
        try (InputStream in = resource.getInputStream()) {
            QuestionsFile qFile = objectMapper.readValue(in, QuestionsFile.class);
            return qFile.exampleQuestions() == null ? List.of() : List.copyOf(qFile.exampleQuestions());
        }
    }

    public static List<DocChunk> chunkAllArticles(List<DocArticle> articles, int targetChars) {
        List<DocChunk> result = new ArrayList<>();
        for (DocArticle article : articles) {
            List<String> sentences = TextProcessor.splitSentences(article.content());
            if (sentences.isEmpty()) {
                continue;
            }
            List<String> titleTokens = List.copyOf(TextProcessor.tokenize(article.title()));
            List<List<String>> groupedSentences = groupSentencesWithOverlap(sentences, targetChars);
            for (int idx = 0; idx < groupedSentences.size(); idx++) {
                List<String> chunkSentences = groupedSentences.get(idx);
                String chunkText = String.join(" ", chunkSentences);
                List<String> tokens = List.copyOf(TextProcessor.tokenize(chunkText));
                String chunkId = article.docId() + "#C" + idx;
                result.add(new DocChunk(
                        chunkId,
                        article.docId(),
                        article.title(),
                        idx,
                        chunkText,
                        List.copyOf(chunkSentences),
                        tokens,
                        titleTokens
                ));
            }
        }
        return result;
    }

    private static List<List<String>> groupSentencesWithOverlap(List<String> sentences, int targetChars) {
        List<List<String>> groups = new ArrayList<>();
        int start = 0;
        while (start < sentences.size()) {
            List<String> current = new ArrayList<>();
            int charLen = 0;
            int end = start;
            while (end < sentences.size()) {
                String sentence = sentences.get(end);
                int nextLen = current.isEmpty() ? sentence.length() : charLen + 1 + sentence.length();
                if (!current.isEmpty() && nextLen > targetChars && current.size() >= 2) {
                    break;
                }
                current.add(sentence);
                charLen = nextLen;
                end++;
                if (charLen >= targetChars && current.size() >= 2) {
                    break;
                }
            }
            groups.add(current);
            if (end >= sentences.size()) {
                break;
            }
            // 1-sentence overlap when advancing, ensuring strict forward progress.
            start = Math.max(start + 1, end - 1);
        }
        return groups;
    }

    public List<DocArticle> getArticles() {
        return articles;
    }

    public List<ExampleQuestion> getExampleQuestions() {
        return exampleQuestions;
    }

    public List<DocChunk> getChunks() {
        return chunks;
    }

    public Map<String, List<Posting>> getInvertedIndex() {
        return invertedIndex;
    }

    public int getDocumentFrequency(String token) {
        return documentFrequency.getOrDefault(token, 0);
    }

    public double getAvgChunkLength() {
        return avgChunkLength;
    }

    public int getTotalChunks() {
        return chunks.size();
    }
}
