package ai.civicresolve.backend.assistant;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Optional selection among approved public answers. Failures return null and never affect main workflows. */
@Component
public class GeminiAssistantProvider implements AssistantProvider {
    private static final Logger log = LoggerFactory.getLogger(GeminiAssistantProvider.class);
    private final ApprovedVariantCatalog approved = new ApprovedVariantCatalog();
    private final boolean enabled;
    private final String provider;
    private final String key;
    private final String model;
    private final int dailyLimit;
    private final HttpClient http;
    private final ObjectMapper mapper;
    private final URI endpoint;
    private final Semaphore inFlight = new Semaphore(3);
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicInteger failures = new AtomicInteger();
    private final AtomicReference<String> diagnostic = new AtomicReference<>("none");
    private final Map<String, String> cache = new ConcurrentHashMap<>();
    private volatile long openUntilMs;
    private volatile LocalDate day = LocalDate.now(ZoneOffset.UTC);

    @Autowired
    public GeminiAssistantProvider(@Value("${civicassist.enabled:false}") boolean enabled,
                                   @Value("${civicassist.provider:gemini}") String provider,
                                   @Value("${GEMINI_API_KEY:}") String key,
                                   @Value("${GEMINI_MODEL:}") String model,
                                   @Value("${civicassist.daily-request-limit:100}") int dailyLimit,
                                   @Value("${civicassist.timeout-ms:7000}") int timeoutMs,
                                   ObjectMapper mapper) {
        this(enabled, provider, key, model, dailyLimit, timeoutMs, mapper,
                URI.create("https://generativelanguage.googleapis.com/v1beta/models/"
                        + (model.matches("[a-zA-Z0-9._-]{3,80}") ? model : "disabled") + ":generateContent"));
    }

    GeminiAssistantProvider(boolean enabled, String provider, String key, String model,
                            int dailyLimit, int timeoutMs, ObjectMapper mapper, URI endpoint) {
        this.enabled = enabled;
        this.provider = provider;
        this.key = key;
        this.model = model;
        this.dailyLimit = Math.max(0, dailyLimit);
        this.mapper = mapper;
        this.endpoint = endpoint;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(Math.max(500, timeoutMs))).build();
        this.timeout = Duration.ofMillis(Math.max(500, timeoutMs));
    }

    private final Duration timeout;

    @Override public String model() { return model; }

    @Override public boolean supports(String canonicalId, String approvedAnswer, String language) {
        return approved.find(canonicalId, approvedAnswer, language) != null;
    }

    String diagnosticCode() { return diagnostic.get(); }

    @Override
    public String generate(String canonicalId, String title, String approvedAnswer, String source) {
        return generate(canonicalId, title, approvedAnswer, source, "en");
    }

    @Override
    public String generate(String canonicalId, String title, String approvedAnswer, String source, String language) {
        ApprovedVariantCatalog.Variant variant = approved.find(canonicalId, approvedAnswer, language);
        if (!enabled || !"gemini".equals(provider) || key.isBlank()
                || variant == null
                || !model.matches("[a-zA-Z0-9._-]{3,80}") || System.currentTimeMillis() < openUntilMs) return null;
        String cacheKey = model + ":" + variant.version() + ":" + language + ":" + canonicalId + ":" + approvedAnswer;
        String cached = cache.get(cacheKey);
        if (cached != null) return cached;
        if (!inFlight.tryAcquire()) return null;
        try {
            synchronized (calls) {
                LocalDate today = LocalDate.now(ZoneOffset.UTC);
                if (!day.equals(today)) { day = today; calls.set(0); }
                if (calls.get() >= dailyLimit) return null;
                calls.incrementAndGet();
            }
            // No user question, conversation, identifiers, database records or reviewer material enters this payload.
            String prompt = "Select the clearest of these two approved public CivicResolve answers for the canonical topic. "
                    + "Return one answer exactly as written, with sourceIds containing only " + canonicalId + ". "
                    + "Do not invent or rewrite text. Canonical topic: " + title + ". Answer A: " + approvedAnswer
                    + " Answer B: " + variant.alternative();
            Map<String, Object> schema = Map.of("type", "object", "properties", Map.of(
                            "answer", Map.of("type", "string", "enum", List.of(approvedAnswer, variant.alternative())),
                            "sourceIds", Map.of("type", "array", "items", Map.of("type", "string", "enum", List.of(canonicalId)),
                                    "minItems", 1, "maxItems", 1)),
                    "required", List.of("answer", "sourceIds"), "additionalProperties", false);
            String body = mapper.writeValueAsString(Map.of("contents", new Object[]{
                    Map.of("parts", new Object[]{Map.of("text", prompt)})},
                    "generationConfig", Map.of("maxOutputTokens", 220, "temperature", 0.1,
                            "responseMimeType", "application/json", "responseJsonSchema", schema)));
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(endpoint)
                    .header("x-goog-api-key", key).header("Content-Type", "application/json")
                    .timeout(timeout).POST(HttpRequest.BodyPublishers.ofString(body)).build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                if (response.statusCode() == 429) openUntilMs = System.currentTimeMillis() + 60_000;
                failed(response.statusCode() == 429 ? "http_429" : response.statusCode() == 503 ? "http_503" : "http_other");
                return null;
            }
            if (response.body().length() > 16_000) { failed("invalid_response"); return null; }
            JsonNode root = mapper.readTree(response.body());
            if (root == null || !root.isObject()) { failed("invalid_response"); return null; }
            JsonNode candidates = root.path("candidates");
            if (!candidates.isArray() || candidates.isEmpty()) { failed("invalid_response"); return null; }
            JsonNode candidate = candidates.get(0);
            if (!candidate.isObject() || !"STOP".equals(candidate.path("finishReason").asText())) {
                failed("invalid_response"); return null;
            }
            JsonNode content = candidate.path("content");
            if (!content.isObject()) { failed("invalid_response"); return null; }
            JsonNode parts = content.path("parts");
            if (!parts.isArray() || parts.isEmpty()) { failed("invalid_response"); return null; }
            JsonNode part = parts.get(0);
            if (!part.isObject() || !part.path("text").isTextual()) { failed("invalid_response"); return null; }
            JsonNode result = mapper.readTree(part.path("text").asText());
            if (result == null || !result.isObject()) { failed("invalid_response"); return null; }
            JsonNode sourceIds = result.path("sourceIds");
            JsonNode answerNode = result.path("answer");
            if (!answerNode.isTextual() || !sourceIds.isArray() || sourceIds.size() != 1
                    || !sourceIds.get(0).isTextual()) { failed("invalid_response"); return null; }
            String answer = answerNode.asText().strip();
            if (!canonicalId.equals(sourceIds.get(0).asText())
                    || answer.isBlank() || answer.length() > 700 || answer.contains("http://") || answer.contains("https://")
                    || !answer.equals(variant.alternative())) { failed("unapproved_answer"); return null; }
            failures.set(0);
            diagnostic.set("none");
            if (cache.size() < 256) cache.put(cacheKey, variant.alternative());
            return variant.alternative();
        } catch (HttpTimeoutException ex) {
            failed("timeout");
            return null;
        } catch (ConnectException ex) {
            failed("connection_error");
            return null;
        } catch (IOException ex) {
            failed("network_error");
            return null;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            failed("interrupted");
            return null;
        } catch (Exception ex) {
            failed("invalid_response");
            return null;
        } finally {
            inFlight.release();
        }
    }

    private void failed(String code) {
        diagnostic.set(code);
        log.warn("CivicAssist provider fallback: {}", code);
        if (failures.incrementAndGet() >= 3) openUntilMs = System.currentTimeMillis() + 60_000;
    }
}
