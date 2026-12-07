package com.example.app.qa;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic text processing: sentence splitting, normalization, stopword
 * removal, lightweight suffix stemming, domain synonyms, and policy/tier guards.
 */
public final class TextProcessor {

    private static final Pattern SENTENCE_SPLIT = Pattern.compile("(?<=[.!?]['\"]?)\\s+(?=[A-Z0-9\"'])");
    private static final Pattern CONTRACTION = Pattern.compile("(?<=[a-z])(?:'s|'ve|'ll|'re|'d|'m|n't)\\b");
    private static final Pattern NUMERIC_COMMAS = Pattern.compile("(?<=\\d),(?=\\d)");
    private static final Pattern NON_ALNUM = Pattern.compile("[^a-z0-9\\s]");
    private static final Pattern NEGATION_ABSOLUTE = Pattern.compile(
            "\\b(unlimited|never|no\\s+limit|no\\s+limits|without\\s+limit|infinite|forever)\\b");
    private static final Pattern GREETING_ONLY = Pattern.compile(
            "^(hi|hello|hey|good\\s+morning|good\\s+afternoon|good\\s+evening|how\\s+are\\s+you|thanks|thank\\s+you|bye|goodbye|ok|okay)[!.?\\s]*$");
    private static final Pattern IRRELEVANT_OR_PERSONAL = Pattern.compile(
            "\\b(weather|temperature|forecast|rain|sunny|climate|joke|poem|riddle|song|movie|cricket|football|bitcoin|stock\\s+price|president|prime\\s+minister|capital\\s+of|what\\s+time\\s+is\\s+it|today'?s\\s+date|my\\s+name|your\\s+name|who\\s+am\\s+i|who\\s+are\\s+you|how\\s+old\\s+are\\s+you|where\\s+are\\s+you\\s+from|what\\s+is\\s+my\\s+email|what'?s\\s+my\\s+email|what\\s+is\\s+my\\s+password|what'?s\\s+my\\s+password|tell\\s+me\\s+my\\s+password|show\\s+my\\s+password)\\b");
    private static final Pattern FOLLOW_UP_CUE = Pattern.compile(
            "^(what\\s+about|how\\s+about|and\\s+for|and\\s+what|what\\s+if|how\\s+long|does\\s+it|is\\s+it|can\\s+it|can\\s+i|can\\s+we|what\\s+are\\s+its|on\\s+(starter|free|basic|hobby|pro|plus|business|growth|enterprise)|for\\s+(starter|free|basic|hobby|pro|plus|business|growth|enterprise|monthly|annual|yearly))\\b|\\b(it|its|that|this|they|them|those)\\b");

    private static final Set<String> STOPWORDS = Set.of(
            "a", "able", "an", "and", "are", "as", "at", "be", "been", "being", "by",
            "can", "could", "did", "do", "does", "doing", "for", "from", "get",
            "had", "has", "have", "having", "how", "i", "if", "in", "into", "is",
            "it", "its", "just", "long", "many", "me", "much", "my", "of", "on", "or",
            "our", "out", "re", "so", "some", "than", "that", "the", "their", "them",
            "then", "there", "these", "they", "this", "to", "too", "up", "us", "use",
            "used", "using", "very", "was", "we", "were", "what", "when", "where",
            "which", "who", "why", "will", "with", "would", "you", "your", "any",
            "each", "also", "about"
    );

    private static final Set<String> BRAND_LOW_WEIGHT_TERMS = Set.of(
            "solstic", "solstice", "platform"
    );

    private static final Set<String> PLAN_TIERS = Set.of(
            "starter", "free", "basic", "hobby", "pro", "plus", "business", "growth", "enterprise"
    );

    private static final Set<String> BILLING_CADENCES = Set.of(
            "monthly", "annual", "yearly"
    );

    private static final Set<String> EXPORT_FORMATS = Set.of(
            "csv", "pdf", "xlsx", "excel", "xml", "tsv"
    );

    private static final Set<String> AUTH_PROTOCOLS = Set.of(
            "saml", "oidc", "oauth", "oauth2", "ldap", "scim"
    );

    private static final Map<String, List<String>> DOMAIN_SYNONYMS = Map.ofEntries(
            Map.entry("maximum", List.of("limit", "cap")),
            Map.entry("max", List.of("limit", "cap")),
            Map.entry("cap", List.of("limit", "maximum")),
            Map.entry("limit", List.of("cap", "maximum")),
            Map.entry("add", List.of("invit", "member")),
            Map.entry("onboard", List.of("invit", "member")),
            Map.entry("coworker", List.of("member", "team")),
            Map.entry("cowork", List.of("member", "team")),
            Map.entry("colleagu", List.of("member", "team")),
            Map.entry("teamm", List.of("member", "team")),
            Map.entry("staff", List.of("member", "team")),
            Map.entry("user", List.of("member", "team")),
            Map.entry("seat", List.of("member", "team")),
            Map.entry("card", List.of("payment", "bill", "renew")),
            Map.entry("credit", List.of("payment", "bill")),
            Map.entry("debit", List.of("payment", "bill")),
            Map.entry("pay", List.of("payment", "bill", "renew")),
            Map.entry("charg", List.of("renew", "bill", "payment")),
            Map.entry("invoic", List.of("bill", "renew")),
            Map.entry("cost", List.of("bill", "refund")),
            Map.entry("price", List.of("bill", "refund")),
            Map.entry("sign", List.of("login", "sso", "saml")),
            Map.entry("signin", List.of("login", "sso")),
            Map.entry("durat", List.of("expir", "minut")),
            Map.entry("valid", List.of("expir", "minut")),
            Map.entry("timeout", List.of("expir", "minut")),
            Map.entry("keep", List.of("retain")),
            Map.entry("stor", List.of("retain"))
    );

    public record TokenEntry(String original, String normalized, boolean stopword) {
    }

    private TextProcessor() {
    }

    public static List<String> splitSentences(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        String[] raw = SENTENCE_SPLIT.split(text.trim());
        List<String> sentences = new ArrayList<>(raw.length);
        for (String s : raw) {
            String trimmed = s.trim();
            if (!trimmed.isEmpty()) {
                sentences.add(trimmed);
            }
        }
        return sentences;
    }

    public static List<TokenEntry> analyzeTokens(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        String cleaned = text.toLowerCase(Locale.ROOT);
        cleaned = NUMERIC_COMMAS.matcher(cleaned).replaceAll("");
        cleaned = CONTRACTION.matcher(cleaned).replaceAll("");
        cleaned = NON_ALNUM.matcher(cleaned).replaceAll(" ");

        String[] parts = cleaned.trim().split("\\s+");
        List<TokenEntry> entries = new ArrayList<>(parts.length);
        for (String raw : parts) {
            if (raw.isEmpty()) {
                continue;
            }
            boolean isNumeric = isDigits(raw);
            if (!isNumeric && raw.length() < 2) {
                continue;
            }
            if (STOPWORDS.contains(raw)) {
                entries.add(new TokenEntry(raw, raw, true));
                continue;
            }
            entries.add(new TokenEntry(raw, stem(raw), false));
        }
        return entries;
    }

    public static List<String> tokenize(String text) {
        List<TokenEntry> analyzed = analyzeTokens(text);
        List<String> result = new ArrayList<>(analyzed.size());
        for (TokenEntry entry : analyzed) {
            if (!entry.stopword()) {
                result.add(entry.normalized());
            }
        }
        return result;
    }

    public static String stem(String word) {
        if (word == null || word.length() <= 3 || isDigits(word)) {
            return word;
        }
        if (word.equals("using") || word.equals("uses") || word.equals("used")) {
            return "use";
        }
        String w = word;
        if (w.endsWith("ies") && w.length() > 4) {
            w = w.substring(0, w.length() - 3) + "y";
        } else if (w.endsWith("ied") && w.length() > 4) {
            w = w.substring(0, w.length() - 3) + "y";
        } else if ((w.endsWith("shes") || w.endsWith("ches") || w.endsWith("xes") || w.endsWith("zes") || w.endsWith("sses"))
                && w.length() > 4) {
            w = w.substring(0, w.length() - 2);
        } else if (w.endsWith("s") && !w.endsWith("ss") && !w.endsWith("us") && !w.endsWith("is") && w.length() > 3) {
            w = w.substring(0, w.length() - 1);
        }

        if (w.endsWith("ing") && w.length() > 5) {
            w = collapseDoubleConsonant(w.substring(0, w.length() - 3));
        } else if (w.endsWith("ed") && w.length() > 4) {
            w = collapseDoubleConsonant(w.substring(0, w.length() - 2));
        }

        if (w.endsWith("e") && w.length() > 4 && !w.endsWith("ee")) {
            w = w.substring(0, w.length() - 1);
        }
        if (w.endsWith("y") && w.length() > 3 && isConsonant(w.charAt(w.length() - 2))) {
            w = w.substring(0, w.length() - 1) + "i";
        }
        return w;
    }

    private static String collapseDoubleConsonant(String stem) {
        int len = stem.length();
        if (len >= 2 && stem.charAt(len - 1) == stem.charAt(len - 2)) {
            char c = stem.charAt(len - 1);
            if (c == 't' || c == 'n' || c == 'p' || c == 'g' || c == 'd' || c == 'l' || c == 'r') {
                return stem.substring(0, len - 1);
            }
        }
        return stem;
    }

    private static boolean isConsonant(char c) {
        return "aeiou".indexOf(c) < 0;
    }

    private static boolean isDigits(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) {
                return false;
            }
        }
        return !s.isEmpty();
    }

    public static double termWeight(String normalizedToken) {
        return BRAND_LOW_WEIGHT_TERMS.contains(normalizedToken) ? 0.15 : 1.0;
    }

    public static List<String> synonymsFor(String normalizedToken) {
        return DOMAIN_SYNONYMS.getOrDefault(normalizedToken, List.of());
    }

    public static boolean hasNegationOrAbsolute(String question) {
        if (question == null) {
            return false;
        }
        Matcher m = NEGATION_ABSOLUTE.matcher(question.toLowerCase(Locale.ROOT));
        return m.find();
    }

    public static boolean isGreeting(String question) {
        if (question == null) {
            return false;
        }
        return GREETING_ONLY.matcher(question.trim().toLowerCase(Locale.ROOT)).matches();
    }

    public static boolean isIrrelevantOrChitChat(String question) {
        if (question == null || question.isBlank()) {
            return false;
        }
        String lower = question.trim().toLowerCase(Locale.ROOT);
        if (GREETING_ONLY.matcher(lower).matches()) {
            return true;
        }
        return IRRELEVANT_OR_PERSONAL.matcher(lower).find();
    }

    public static boolean looksLikeFollowUp(String message) {
        if (message == null || message.isBlank()) {
            return false;
        }
        String lower = message.trim().toLowerCase(Locale.ROOT);
        if (FOLLOW_UP_CUE.matcher(lower).find()) {
            return true;
        }
        return tokenize(message).size() <= 3;
    }

    public static Set<String> extractPlanTiers(List<TokenEntry> entries) {
        Set<String> found = new LinkedHashSet<>();
        for (TokenEntry e : entries) {
            if (!e.stopword() && PLAN_TIERS.contains(e.original())) {
                found.add(e.original());
            }
        }
        return found;
    }

    public static Set<String> extractBillingCadences(List<TokenEntry> entries) {
        Set<String> found = new LinkedHashSet<>();
        for (TokenEntry e : entries) {
            if (!e.stopword() && BILLING_CADENCES.contains(e.original())) {
                found.add(e.original());
            }
        }
        return found;
    }

    public static Set<String> extractPlanTiersFromText(String text) {
        return extractPlanTiers(analyzeTokens(text));
    }

    public static Set<String> extractBillingCadencesFromText(String text) {
        return extractBillingCadences(analyzeTokens(text));
    }

    public static Set<String> extractExportFormatsFromText(String text) {
        return extractMatchingOriginals(analyzeTokens(text), EXPORT_FORMATS);
    }

    public static Set<String> extractAuthProtocolsFromText(String text) {
        return extractMatchingOriginals(analyzeTokens(text), AUTH_PROTOCOLS);
    }

    private static Set<String> extractMatchingOriginals(List<TokenEntry> entries, Set<String> vocabulary) {
        Set<String> found = new LinkedHashSet<>();
        for (TokenEntry e : entries) {
            if (!e.stopword() && vocabulary.contains(e.original())) {
                found.add(e.original());
            }
        }
        return found;
    }

    /**
     * Splits compound queries like "How do I reset my password and connect to Salesforce?"
     * into individual sub-questions only when each clause carries >= 2 meaningful tokens.
     */
    public static List<String> splitMultiPartQuestion(String question) {
        if (question == null || question.isBlank()) {
            return List.of();
        }
        String trimmed = question.trim();
        List<String> initialParts = new ArrayList<>();
        for (String byQMark : trimmed.split("\\?")) {
            String p = byQMark.trim();
            if (!p.isEmpty()) {
                initialParts.add(p);
            }
        }
        if (initialParts.isEmpty()) {
            return List.of(trimmed);
        }

        List<String> result = new ArrayList<>();
        for (String part : initialParts) {
            String[] andSplit = part.split("(?i)\\s+and\\s+");
            if (andSplit.length == 2
                    && tokenize(andSplit[0]).size() >= 2
                    && tokenize(andSplit[1]).size() >= 2
                    && !looksLikePairedEntity(andSplit[0], andSplit[1])) {
                result.add(andSplit[0].trim());
                result.add(andSplit[1].trim());
            } else {
                result.add(part);
            }
        }
        return result.isEmpty() ? List.of(trimmed) : result;
    }

    private static boolean looksLikePairedEntity(String left, String right) {
        // Keep queries like "Growth and Enterprise plans" or "Growth and Enterprise API limits" together.
        String leftLower = left.toLowerCase(Locale.ROOT);
        String rightLower = right.toLowerCase(Locale.ROOT);
        boolean leftHasTier = PLAN_TIERS.stream().anyMatch(leftLower::contains);
        boolean rightHasTier = PLAN_TIERS.stream().anyMatch(rightLower::contains);
        boolean rightHasVerbOrInterrogative = rightLower.matches(".*\\b(how|what|when|where|can|do|does|is|are|enable|reset|export|connect|invite)\\b.*");
        return leftHasTier && rightHasTier && !rightHasVerbOrInterrogative;
    }

    public static Map<String, Integer> termFrequencies(List<String> tokens) {
        Map<String, Integer> freqs = new LinkedHashMap<>();
        for (String token : tokens) {
            freqs.merge(token, 1, Integer::sum);
        }
        return freqs;
    }
}
