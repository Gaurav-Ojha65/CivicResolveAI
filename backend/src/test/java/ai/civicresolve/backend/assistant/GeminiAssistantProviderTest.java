package ai.civicresolve.backend.assistant;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class GeminiAssistantProviderTest {
    private static final String TRACKING = "Open Track and enter your reference and one-time tracking secret. The secret is shown only at submission and should be kept private. CivicAssist never needs it. Tracking shows status and a public timeline.";
    private static final String TRACKING_VARIANT = "To follow the progress of a complaint, open Track, then enter your reference number and private tracking secret. You are given this secret only when you first submit the complaint, and CivicAssist will never ask for it. Once entered, tracking will display the current status and a public timeline of events.";
    private static final String SUBMIT_HI = "Submit पेज खोलें और वित्तीय समस्या 20 से 5000 अक्षरों में लिखें। इस डेमो में केवल काल्पनिक जानकारी दें। रसीद पर मिला संदर्भ और गोपनीय कोड सुरक्षित रखें।";
    private static final String SUBMIT_HI_VARIANT = "सबमिट पेज खोलें और वित्तीय समस्या 20 से 5000 अक्षरों में लिखें। इस डेमो में केवल काल्पनिक जानकारी दें। रसीद पर मिला संदर्भ और गोपनीय कोड सुरक्षित रखें।";

    @Test void outboundPayloadContainsOnlyCuratedKnowledge() throws Exception {
        AtomicReference<String> payload = new AtomicReference<>();
        AtomicReference<String> header = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/generate", exchange -> {
            payload.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            header.set(exchange.getRequestHeaders().getFirst("x-goog-api-key"));
            String text = new ObjectMapper().writeValueAsString(java.util.Map.of("answer", TRACKING_VARIANT,
                    "sourceIds", java.util.List.of("tracking")));
            byte[] body = ("{\"candidates\":[{\"finishReason\":\"STOP\",\"content\":{\"parts\":[{\"text\":"
                    + new ObjectMapper().writeValueAsString(text) + "}]}}]}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            GeminiAssistantProvider provider = new GeminiAssistantProvider(true, "gemini", "test-key", "test-model", 2,
                    1000, new ObjectMapper(), java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/generate"));
            assertThat(provider.generate("tracking", "Track", TRACKING, "docs/SECURITY.md")).isEqualTo(TRACKING_VARIANT);
            assertThat(payload.get()).contains(TRACKING, TRACKING_VARIANT, "tracking")
                    .contains("responseMimeType", "application/json", "responseJsonSchema", "required")
                    .doesNotContain("test-key", "trk_", "reviewer", "raw question", "private note");
            assertThat(header.get()).isEqualTo("test-key");
            assertThat(provider.generate("tracking", "Track", TRACKING, "docs/SECURITY.md")).isEqualTo(TRACKING_VARIANT);
        } finally { server.stop(0); }
    }

    @Test void missingKeyAndInvalidModelRemainLocal() {
        GeminiAssistantProvider provider = new GeminiAssistantProvider(true, "gemini", "", "invalid model", 2,
                1000, new ObjectMapper(), java.net.URI.create("http://127.0.0.1:1/generate"));
        assertThat(provider.generate("tracking", "Track", "Approved text", "docs/SECURITY.md")).isNull();
    }

    @Test void onlyReviewedPublicAlternativesCanUseTheProvider() {
        GeminiAssistantProvider provider = new GeminiAssistantProvider(true, "gemini", "test-key", "test-model", 2,
                1000, new ObjectMapper(), java.net.URI.create("http://127.0.0.1:1/generate"));
        assertThat(provider.supports("tracking", TRACKING, "en")).isTrue();
        assertThat(provider.supports("tracking", "Stale answer", "en")).isFalse();
        assertThat(provider.supports("tracking", TRACKING, "hi")).isFalse();
        assertThat(provider.supports("models", "Reviewer-only model details", "en")).isFalse();
        assertThat(provider.supports("secret_hi", "संदर्भ संख्या के साथ एक बार मिला गोपनीय कोड आवश्यक है। CivicAssist को यह कोड न बताएँ। इस डेमो में खोया कोड वापस नहीं मिल सकता।", "hi")).isFalse();
    }

    @Test void unavailableProviderHasSanitizedDiagnosticAndNoRetry() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/generate", exchange -> {
            calls.incrementAndGet();
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        server.start();
        try {
            var uri = java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/generate");
            GeminiAssistantProvider provider = new GeminiAssistantProvider(true, "gemini", "test-key", "test-model", 1,
                    1000, new ObjectMapper(), uri);
            assertThat(provider.generate("tracking", "Track", TRACKING, "docs/SECURITY.md")).isNull();
            assertThat(provider.diagnosticCode()).isEqualTo("http_503");
            assertThat(provider.generate("tracking", "Track", TRACKING, "docs/SECURITY.md")).isNull();
            assertThat(calls.get()).isEqualTo(1);
        } finally { server.stop(0); }
    }

    @Test void quotaAndHttpFailuresReturnLocalFallbackSignal() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/generate", exchange -> {
            calls.incrementAndGet();
            exchange.sendResponseHeaders(429, -1);
            exchange.close();
        });
        server.start();
        try {
            var uri = java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/generate");
            GeminiAssistantProvider provider = new GeminiAssistantProvider(true, "gemini", "test-key", "test-model", 1,
                    1000, new ObjectMapper(), uri);
            assertThat(provider.generate("tracking", "Track", TRACKING, "docs/SECURITY.md")).isNull();
            assertThat(provider.diagnosticCode()).isEqualTo("http_429");
            assertThat(provider.generate("tracking", "Track", TRACKING, "docs/SECURITY.md")).isNull();
            assertThat(calls.get()).isEqualTo(1);
        } finally { server.stop(0); }
    }

    @Test void invalidProviderResponseReturnsLocalFallbackSignal() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/generate", exchange -> {
            byte[] body = "{\"unexpected\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var uri = java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/generate");
            GeminiAssistantProvider provider = new GeminiAssistantProvider(true, "gemini", "test-key", "test-model", 1,
                    1000, new ObjectMapper(), uri);
            assertThat(provider.generate("tracking", "Track", TRACKING, "docs/SECURITY.md")).isNull();
            assertThat(provider.diagnosticCode()).isEqualTo("invalid_response");
        } finally { server.stop(0); }
    }

    @Test void malformedAndWrongTypeResponsesAlwaysFallBack() throws Exception {
        AtomicReference<String> responseBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/generate", exchange -> {
            byte[] body = responseBody.get().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            ObjectMapper mapper = new ObjectMapper();
            String prefix = "{\"candidates\":[{\"finishReason\":\"STOP\",\"content\":{\"parts\":[{\"text\":";
            String suffix = "}]}}]}";
            var invalid = java.util.List.of(
                    "[]", "null", "{\"candidates\":[]}", "{\"candidates\":[null]}",
                    "{\"candidates\":[{\"finishReason\":\"MAX_TOKENS\"}]}",
                    prefix + "null" + suffix,
                    prefix + mapper.writeValueAsString("{") + suffix,
                    prefix + mapper.writeValueAsString("[]") + suffix,
                    prefix + mapper.writeValueAsString("{\"answer\":null,\"sourceIds\":[\"tracking\"]}") + suffix,
                    prefix + mapper.writeValueAsString("{\"answer\":\"Use the Track page.\",\"sourceIds\":null}") + suffix,
                    prefix + mapper.writeValueAsString("{\"answer\":\"Use the Track page.\",\"sourceIds\":[1]}") + suffix);
            var uri = java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/generate");
            for (String body : invalid) {
                responseBody.set(body);
                GeminiAssistantProvider provider = new GeminiAssistantProvider(true, "gemini", "test-key", "test-model",
                        1, 1000, mapper, uri);
                assertThat(provider.generate("tracking", "Track", TRACKING, "docs/SECURITY.md"))
                        .as("Invalid Gemini response: %s", body).isNull();
            }
        } finally { server.stop(0); }
    }

    @Test void unsupportedCitationOrInventedContentIsRejected() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        java.util.concurrent.atomic.AtomicInteger count = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/generate", exchange -> {
            String text = count.incrementAndGet() == 1
                    ? "{\"answer\":\"Use the Track page.\",\"sourceIds\":[\"other\"]}"
                    : "{\"answer\":\"Guaranteed instant refund.\",\"sourceIds\":[\"tracking\"]}";
            String encoded = new ObjectMapper().writeValueAsString(text);
            byte[] body = ("{\"candidates\":[{\"finishReason\":\"STOP\",\"content\":{\"parts\":[{\"text\":" + encoded + "}]}}]}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var uri = java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/generate");
            GeminiAssistantProvider provider = new GeminiAssistantProvider(true, "gemini", "test-key", "test-model", 3,
                    1000, new ObjectMapper(), uri);
            assertThat(provider.generate("tracking", "Track", TRACKING, "docs/SECURITY.md")).isNull();
            assertThat(provider.generate("tracking", "Track", TRACKING, "docs/SECURITY.md")).isNull();
        } finally { server.stop(0); }
    }

    @Test void reversalsOfNegationAndActorAreRejected() throws Exception {
        AtomicReference<String> generated = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/generate", exchange -> {
            String encoded = new ObjectMapper().writeValueAsString(generated.get());
            byte[] body = ("{\"candidates\":[{\"finishReason\":\"STOP\",\"content\":{\"parts\":[{\"text\":" + encoded + "}]}}]}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var uri = java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/generate");
            generated.set("{\"answer\":\"CivicAssist will ask for your tracking secret.\",\"sourceIds\":[\"tracking\"]}");
            assertThat(new GeminiAssistantProvider(true, "gemini", "test-key", "test-model", 2, 1000,
                    new ObjectMapper(), uri).generate("tracking", "Track", TRACKING, "docs/SECURITY.md"))
                    .isNull();
            generated.set("{\"answer\":\"Tracking guarantees complaint approval in 2 days.\",\"sourceIds\":[\"tracking\"]}");
            assertThat(new GeminiAssistantProvider(true, "gemini", "test-key", "test-model", 2, 1000,
                    new ObjectMapper(), uri).generate("tracking", "Track", TRACKING, "docs/SECURITY.md"))
                    .isNull();
            generated.set(new ObjectMapper().writeValueAsString(java.util.Map.of("answer", TRACKING_VARIANT,
                    "sourceIds", java.util.List.of("tracking"))));
            assertThat(new GeminiAssistantProvider(true, "gemini", "test-key", "test-model", 2, 1000,
                    new ObjectMapper(), uri).generate("tracking", "Track", TRACKING, "docs/SECURITY.md"))
                    .isEqualTo(TRACKING_VARIANT);
        } finally { server.stop(0); }
    }

    @Test void hindiPublicKnowledgeUsesHindiInstructionAndKeepsNegation() throws Exception {
        AtomicReference<String> payload = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/generate", exchange -> {
            payload.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String text = new ObjectMapper().writeValueAsString(java.util.Map.of("answer", SUBMIT_HI_VARIANT,
                    "sourceIds", java.util.List.of("submit_hi")));
            String encoded = new ObjectMapper().writeValueAsString(text);
            byte[] body = ("{\"candidates\":[{\"finishReason\":\"STOP\",\"content\":{\"parts\":[{\"text\":" + encoded + "}]}}]}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var uri = java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/generate");
            GeminiAssistantProvider provider = new GeminiAssistantProvider(true, "gemini", "test-key", "test-model", 1,
                    1000, new ObjectMapper(), uri);
            assertThat(provider.generate("submit_hi", "शिकायत कैसे दर्ज करें", SUBMIT_HI,
                    "docs/SECURITY.md", "hi")).isEqualTo(SUBMIT_HI_VARIANT);
            assertThat(payload.get()).contains(SUBMIT_HI, SUBMIT_HI_VARIANT, "submit_hi").doesNotContain("test-key");
        } finally { server.stop(0); }
    }

    @Test void timeoutReturnsLocalFallbackSignal() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/generate", exchange -> {
            try { Thread.sleep(900); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            try { exchange.sendResponseHeaders(200, -1); } catch (java.io.IOException ignored) { }
            exchange.close();
        });
        server.start();
        try {
            var uri = java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/generate");
            GeminiAssistantProvider provider = new GeminiAssistantProvider(true, "gemini", "test-key", "test-model", 1,
                    500, new ObjectMapper(), uri);
            assertThat(provider.generate("tracking", "Track", TRACKING, "docs/SECURITY.md")).isNull();
            assertThat(provider.diagnosticCode()).isEqualTo("timeout");
        } finally { server.stop(0); }
    }
}
