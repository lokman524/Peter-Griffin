package org.petergriffin.backend.dialogue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.petergriffin.backend.prompt.Prompt;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Provider-specific contract tests: a JDK {@link HttpServer} on an ephemeral
 * loopback port records URL, method, headers and JSON body for each supported
 * LLM provider without Mockito or a Spring context.
 */
class DialogueProvidersTest {

    private static final String USER_AGENT = "peter-griffin-provider-test/1.0";
    private static final String USER_PROMPT = "Photosynthesis converts light into energy.";

    private HttpServer server;
    private String baseUrl;
    private Prompt prompt;

    private final AtomicInteger requestCount = new AtomicInteger();
    private volatile String requestMethod;
    private volatile String requestPath;
    private volatile String requestQuery;
    private volatile Map<String, List<String>> requestHeaders = Map.of();
    private volatile String requestBody;

    private volatile int responseStatus;
    private final AtomicReference<String> responseBody = new AtomicReference<>();

    @BeforeEach
    void startServer() throws IOException {
        responseStatus = 200;
        responseBody.set("{}");
        requestCount.set(0);

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        prompt = new Prompt(USER_PROMPT);
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    // ---- OpenAI-compatible ---------------------------------------------

    @Test
    void openAiProviderSendsChatCompletionsWithBearerAuth() throws Exception {
        TestConfig cfg = new TestConfig();
        cfg.provider = "openai";
        cfg.openai = new DialogueService.OpenAiConfig(
                "openai-test-key", baseUrl + "/v1/chat/completions", "gpt-test-model");
        responseBody.set("{\"choices\":[{\"message\":{\"content\":\"Line one/Line two\"}}]}");

        List<String> lines = cfg.build().GenerateDialogues(prompt);

        assertEquals(List.of("Line one", "Line two"), lines);
        assertEquals("POST", requestMethod);
        assertEquals("/v1/chat/completions", requestPath);
        assertEquals("Bearer openai-test-key", header("Authorization"));
        assertNull(header("x-opencode-session"), "x-opencode-session is OpenCode-only");
        assertEquals(USER_AGENT, header("User-Agent"));
        assertTrue(header("Content-Type").startsWith("application/json"));

        JSONObject payload = new JSONObject(requestBody);
        assertEquals("gpt-test-model", payload.getString("model"));
        JSONArray messages = payload.getJSONArray("messages");
        assertEquals(2, messages.length());
        JSONObject system = messages.getJSONObject(0);
        assertEquals(Set.of("role", "content"), system.keySet());
        assertEquals("system", system.getString("role"));
        assertEquals(prompt.getPromptSettings(), system.getString("content"));
        JSONObject user = messages.getJSONObject(1);
        assertEquals(Set.of("role", "content"), user.keySet());
        assertEquals("user", user.getString("role"));
        assertEquals(prompt.getPromptContent(), user.getString("content"));
    }

    @Test
    void openAiCompatibleAliasParsesArrayContent() throws Exception {
        TestConfig cfg = new TestConfig();
        cfg.provider = "openai-compatible";
        cfg.openai = new DialogueService.OpenAiConfig(
                "openai-test-key", baseUrl + "/v1/chat/completions", "gpt-test-model");
        responseBody.set("{\"choices\":[{\"message\":{\"content\":["
                + "{\"type\":\"text\",\"text\":\"Array one/\"},"
                + "{\"type\":\"text\",\"text\":\"Array two\"}]}}]}");

        List<String> lines = cfg.build().GenerateDialogues(prompt);

        assertEquals(List.of("Array one", "Array two"), lines);
        assertEquals(1, requestCount.get());
        assertEquals("Bearer openai-test-key", header("Authorization"));
        assertNull(header("x-opencode-session"));
    }

    // ---- Anthropic -----------------------------------------------------

    @Test
    void anthropicProviderSendsNativeMessagesRequest() throws Exception {
        TestConfig cfg = new TestConfig();
        cfg.provider = "anthropic";
        cfg.maxTokens = 1234;
        cfg.anthropic = new DialogueService.AnthropicConfig(
                "sk-ant-anthropic-test-key", "claude-test-model", baseUrl + "/v1/", "2023-06-01");
        responseBody.set("{\"content\":["
                + "{\"type\":\"text\",\"text\":\"Anthropic one/\"},"
                + "{\"type\":\"text\",\"text\":\"Anthropic two\"}]}");

        List<String> lines = cfg.build().GenerateDialogues(prompt);

        assertEquals(List.of("Anthropic one", "Anthropic two"), lines);
        assertEquals("POST", requestMethod);
        assertEquals("/v1/messages", requestPath, "Anthropic base URL must append /messages");
        assertEquals("sk-ant-anthropic-test-key", header("x-api-key"));
        assertEquals("2023-06-01", header("anthropic-version"));
        assertNull(header("Authorization"), "Anthropic uses x-api-key, not Authorization");
        assertNull(header("x-opencode-session"));
        assertEquals(USER_AGENT, header("User-Agent"));
        assertTrue(header("Content-Type").startsWith("application/json"));
        assertTrue(header("Accept").contains("application/json"));

        JSONObject payload = new JSONObject(requestBody);
        assertEquals("claude-test-model", payload.getString("model"));
        assertEquals(1234, payload.getInt("max_tokens"));
        assertEquals(prompt.getPromptSettings(), payload.getString("system"));
        JSONArray messages = payload.getJSONArray("messages");
        assertEquals(1, messages.length());
        JSONObject user = messages.getJSONObject(0);
        assertEquals(Set.of("role", "content"), user.keySet());
        assertEquals("user", user.getString("role"));
        assertEquals(prompt.getPromptContent(), user.getString("content"));
    }

    // ---- Gemini --------------------------------------------------------

    @Test
    void geminiProviderSendsNativeGenerateContentRequest() throws Exception {
        TestConfig cfg = new TestConfig();
        cfg.provider = "gemini";
        cfg.maxTokens = 777;
        cfg.gemini = new DialogueService.GeminiConfig(
                "AIza-gemini-test-key", "", "models/gemini-test-model", baseUrl + "/v1beta/models/");
        responseBody.set("{\"candidates\":[{\"content\":{\"parts\":["
                + "{\"text\":\"Gemini one/\"},{\"text\":\"Gemini two\"}]}}]}");

        List<String> lines = cfg.build().GenerateDialogues(prompt);

        assertEquals(List.of("Gemini one", "Gemini two"), lines);
        assertEquals("POST", requestMethod);
        assertEquals("/v1beta/models/gemini-test-model:generateContent", requestPath);
        assertNull(requestQuery, "the API key must never be placed in the URL query");
        assertEquals("AIza-gemini-test-key", header("x-goog-api-key"));
        assertNull(header("Authorization"));
        assertNull(header("x-opencode-session"));
        assertEquals(USER_AGENT, header("User-Agent"));

        JSONObject payload = new JSONObject(requestBody);
        JSONObject systemInstruction = payload.getJSONObject("system_instruction");
        assertEquals(prompt.getPromptSettings(),
                systemInstruction.getJSONArray("parts").getJSONObject(0).getString("text"));
        JSONArray contents = payload.getJSONArray("contents");
        assertEquals(1, contents.length());
        JSONObject userContent = contents.getJSONObject(0);
        assertEquals("user", userContent.getString("role"));
        assertEquals(prompt.getPromptContent(),
                userContent.getJSONArray("parts").getJSONObject(0).getString("text"));
        assertEquals(777, payload.getJSONObject("generationConfig").getInt("maxOutputTokens"));
    }

    @Test
    void geminiFallsBackToGoogleApiKey() throws Exception {
        TestConfig cfg = new TestConfig();
        cfg.provider = "google";
        cfg.gemini = new DialogueService.GeminiConfig(
                "", "AIza-google-fallback-key", "gemini-test-model", baseUrl + "/v1beta/models");
        responseBody.set("{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Fallback line\"}]}}]}");

        List<String> lines = cfg.build().GenerateDialogues(prompt);

        assertEquals(List.of("Fallback line"), lines);
        assertEquals("AIza-google-fallback-key", header("x-goog-api-key"));
        assertNull(header("Authorization"));
    }

    @Test
    void geminiBlockedOrMissingCandidatesFailClearly() {
        TestConfig cfg = new TestConfig();
        cfg.provider = "gemini";
        cfg.gemini = new DialogueService.GeminiConfig(
                "gemini-key", "", "gemini-test-model", baseUrl + "/v1beta/models");
        DialogueService service = cfg.build();

        responseBody.set("{\"promptFeedback\":{\"blockReason\":\"SAFETY\"}}");
        DialogueServiceException blocked = assertThrows(
                DialogueServiceException.class, () -> service.GenerateDialogues(prompt));
        assertEquals("dialogue", blocked.stage());
        assertTrue(blocked.getMessage().contains("blocked"), "message was: " + blocked.getMessage());
        assertTrue(blocked.getMessage().contains("SAFETY"), "message was: " + blocked.getMessage());

        responseBody.set("{}");
        DialogueServiceException missing = assertThrows(
                DialogueServiceException.class, () -> service.GenerateDialogues(prompt));
        assertTrue(missing.getMessage().contains("candidates"), "message was: " + missing.getMessage());
        assertEquals(2, requestCount.get(), "failures must not be cached");
    }

    // ---- Azure OpenAI --------------------------------------------------

    @Test
    void azureOpenAiProviderUsesDeploymentUrlAndApiKeyHeader() throws Exception {
        TestConfig cfg = new TestConfig();
        cfg.provider = "azure-openai";
        cfg.azure = new DialogueService.AzureOpenAiConfig(
                "azure-test-key", baseUrl + "/", "my-deployment", "2025-01-01");
        responseBody.set("{\"choices\":[{\"message\":{\"content\":\"Azure one/Azure two\"}}]}");

        List<String> lines = cfg.build().GenerateDialogues(prompt);

        assertEquals(List.of("Azure one", "Azure two"), lines);
        assertEquals("POST", requestMethod);
        assertEquals("/openai/deployments/my-deployment/chat/completions", requestPath);
        assertEquals("api-version=2025-01-01", requestQuery);
        assertEquals("azure-test-key", header("api-key"));
        assertNull(header("Authorization"), "Azure uses api-key, not Authorization");
        assertNull(header("x-opencode-session"));
        assertEquals(USER_AGENT, header("User-Agent"));

        JSONObject payload = new JSONObject(requestBody);
        assertEquals("my-deployment", payload.getString("model"));
        JSONArray messages = payload.getJSONArray("messages");
        assertEquals(2, messages.length());
        assertEquals("system", messages.getJSONObject(0).getString("role"));
        assertEquals(prompt.getPromptSettings(), messages.getJSONObject(0).getString("content"));
        assertEquals("user", messages.getJSONObject(1).getString("role"));
        assertEquals(prompt.getPromptContent(), messages.getJSONObject(1).getString("content"));
    }

    // ---- Aliases / errors / redaction ----------------------------------

    @Test
    void providerAliasesAreCaseInsensitive() {
        assertEquals(LlmProvider.OPENCODE, LlmProvider.parse(""));
        assertEquals(LlmProvider.OPENCODE, LlmProvider.parse(" OpenCode "));
        assertEquals(LlmProvider.OPENAI, LlmProvider.parse("openai-compatible"));
        assertEquals(LlmProvider.OPENAI, LlmProvider.parse("OPENAI"));
        assertEquals(LlmProvider.ANTHROPIC, LlmProvider.parse("claude"));
        assertEquals(LlmProvider.GEMINI, LlmProvider.parse("google"));
        assertEquals(LlmProvider.AZURE_OPENAI, LlmProvider.parse("azure"));
    }

    @Test
    void missingKeyNamesActiveProviderEnvVarAndMakesNoRequest() {
        Map<String, String> expectedEnv = new LinkedHashMap<>();
        expectedEnv.put("opencode", "OPENCODE_API_KEY");
        expectedEnv.put("openai", "OPENAI_API_KEY");
        expectedEnv.put("anthropic", "ANTHROPIC_API_KEY");
        expectedEnv.put("gemini", "GEMINI_API_KEY");
        expectedEnv.put("azure-openai", "AZURE_OPENAI_API_KEY");

        for (Map.Entry<String, String> entry : expectedEnv.entrySet()) {
            TestConfig cfg = new TestConfig();
            cfg.provider = entry.getKey();
            if ("azure-openai".equals(entry.getKey())) {
                cfg.azure = new DialogueService.AzureOpenAiConfig(
                        "", baseUrl, "my-deployment", "2024-10-21");
            }
            DialogueServiceException thrown = assertThrows(
                    DialogueServiceException.class,
                    () -> cfg.build().GenerateDialogues(prompt),
                    "provider " + entry.getKey() + " must reject a missing key");
            assertTrue(thrown.getMessage().contains(entry.getValue()),
                    "provider " + entry.getKey() + " message must name " + entry.getValue()
                            + ", was: " + thrown.getMessage());
            assertEquals(0, requestCount.get(),
                    "no request may be made for " + entry.getKey() + " without a key");
        }
    }

    @Test
    void azureRequiresEndpointAndDeployment() {
        TestConfig noEndpoint = new TestConfig();
        noEndpoint.provider = "azure-openai";
        noEndpoint.azure = new DialogueService.AzureOpenAiConfig(
                "azure-key", "", "my-deployment", "2024-10-21");
        DialogueServiceException endpointError = assertThrows(
                DialogueServiceException.class, () -> noEndpoint.build().GenerateDialogues(prompt));
        assertTrue(endpointError.getMessage().contains("AZURE_OPENAI_ENDPOINT"),
                "message was: " + endpointError.getMessage());

        TestConfig noDeployment = new TestConfig();
        noDeployment.provider = "azure-openai";
        noDeployment.azure = new DialogueService.AzureOpenAiConfig(
                "azure-key", baseUrl, "", "2024-10-21");
        DialogueServiceException deploymentError = assertThrows(
                DialogueServiceException.class, () -> noDeployment.build().GenerateDialogues(prompt));
        assertTrue(deploymentError.getMessage().contains("AZURE_OPENAI_DEPLOYMENT"),
                "message was: " + deploymentError.getMessage());
        assertEquals(0, requestCount.get(), "config errors must make no request");
    }

    @Test
    void unknownProviderListsAllowedValuesAndMakesNoRequest() {
        TestConfig cfg = new TestConfig();
        cfg.provider = "definitely-not-a-provider";

        DialogueServiceException thrown = assertThrows(
                DialogueServiceException.class, () -> cfg.build().GenerateDialogues(prompt));

        assertTrue(thrown.getMessage().contains("LLM_PROVIDER"),
                "message was: " + thrown.getMessage());
        for (String allowed : List.of("opencode", "openai", "anthropic", "gemini", "azure-openai")) {
            assertTrue(thrown.getMessage().contains(allowed),
                    "message must list " + allowed + ", was: " + thrown.getMessage());
        }
        assertEquals(0, requestCount.get());
    }

    @Test
    void errorBodyRedactsActiveKeyAndCommonTokenPatternsButKeepsProse() {
        TestConfig cfg = new TestConfig();
        cfg.provider = "openai";
        cfg.openai = new DialogueService.OpenAiConfig(
                "custom-active-secret-value", baseUrl + "/v1/chat/completions", "gpt-test-model");
        responseStatus = 401;
        responseBody.set("{\"error\":{\"message\":\"provider-denied for custom-active-secret-value "
                + "sk-ant-api03-AAA sk-proj-BBB oc_sk_FFF AIzaSyCCC gsk_DDD xai-EEE Bearer GGG "
                + "ordinary: risk-free task-force desk-lamp\"}}");

        DialogueServiceException thrown = assertThrows(
                DialogueServiceException.class, () -> cfg.build().GenerateDialogues(prompt));

        String message = thrown.getMessage();
        assertNotNull(message);
        assertTrue(message.contains("401"), "message must name the status, was: " + message);
        assertTrue(message.contains("provider-denied"), "message must keep the body marker, was: " + message);
        assertTrue(message.contains("ordinary: risk-free task-force desk-lamp"),
                "ordinary prose must not be redacted, was: " + message);
        for (String secret : List.of("custom-active-secret-value", "sk-ant-api03-AAA", "sk-proj-BBB",
                "oc_sk_FFF", "AIzaSyCCC", "gsk_DDD", "xai-EEE", "GGG")) {
            assertFalse(message.contains(secret), "secret leaked (" + secret + "): " + message);
        }
        assertTrue(message.contains("sk-ant-[REDACTED]"), "message was: " + message);
        assertTrue(message.contains("sk-[REDACTED]"), "message was: " + message);
        assertTrue(message.contains("oc_sk_[REDACTED]"), "message was: " + message);
        assertTrue(message.contains("AIza[REDACTED]"), "message was: " + message);
        assertTrue(message.contains("Bearer [REDACTED]"), "message was: " + message);
        assertEquals("dialogue", thrown.stage());
    }

    @Test
    void activeKeyWithNonTokenCharactersIsRedactedWholeBeforePatterns() {
        TestConfig cfg = new TestConfig();
        cfg.provider = "openai";
        cfg.openai = new DialogueService.OpenAiConfig(
                "sk-abc.def", baseUrl + "/v1/chat/completions", "gpt-test-model");
        responseStatus = 401;
        responseBody.set("{\"error\":{\"message\":\"provider-denied for sk-abc.def "
                + "and sk-other-token\"}}");

        DialogueServiceException thrown = assertThrows(
                DialogueServiceException.class, () -> cfg.build().GenerateDialogues(prompt));

        String message = thrown.getMessage();
        assertTrue(message.contains("provider-denied"), "message was: " + message);
        assertFalse(message.contains("sk-abc.def"), "configured key leaked: " + message);
        assertFalse(message.contains(".def"), "key tail leaked: " + message);
        assertFalse(message.contains("sk-other-token"), "pattern token leaked: " + message);
        assertTrue(message.contains("sk-[REDACTED]"), "message was: " + message);
        assertFalse(message.contains("sk-[REDACTED].def"), "partial rewrite leaked a tail: " + message);
    }

    @Test
    void largeErrorBodyIsCapped() {
        TestConfig cfg = new TestConfig();
        cfg.provider = "anthropic";
        cfg.anthropic = new DialogueService.AnthropicConfig(
                "sk-ant-secret-key", "claude-test-model", baseUrl + "/v1", "2023-06-01");
        responseStatus = 500;
        responseBody.set("failure " + "x".repeat(10_000));

        DialogueServiceException thrown = assertThrows(
                DialogueServiceException.class, () -> cfg.build().GenerateDialogues(prompt));

        String message = thrown.getMessage();
        assertTrue(message.contains("500"));
        assertTrue(message.contains("failure"));
        assertTrue(message.contains("truncated"), "large bodies must be capped, was: " + message);
        assertTrue(message.length() < 6000, "message must stay bounded, length was: " + message.length());
        assertFalse(message.contains("sk-ant-secret-key"));
    }

    // ---- Test harness --------------------------------------------------

    private static final class TestConfig {
        String provider = "opencode";
        int connectTimeoutMs = 1000;
        int readTimeoutMs = 2000;
        String userAgent = USER_AGENT;
        int maxTokens = 2048;
        DialogueService.OpenCodeConfig opencode =
                new DialogueService.OpenCodeConfig("", "", "");
        DialogueService.OpenAiConfig openai =
                new DialogueService.OpenAiConfig("", "", "");
        DialogueService.AnthropicConfig anthropic =
                new DialogueService.AnthropicConfig("", "", "", "");
        DialogueService.GeminiConfig gemini =
                new DialogueService.GeminiConfig("", "", "", "");
        DialogueService.AzureOpenAiConfig azure =
                new DialogueService.AzureOpenAiConfig("", "", "", "");

        DialogueService build() {
            return new DialogueService(new DialogueService.Config(
                    provider,
                    connectTimeoutMs,
                    readTimeoutMs,
                    userAgent,
                    maxTokens,
                    opencode,
                    openai,
                    anthropic,
                    gemini,
                    azure));
        }
    }

    private String header(String name) {
        for (Map.Entry<String, List<String>> entry : requestHeaders.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(name)) {
                return entry.getValue().isEmpty() ? "" : entry.getValue().get(0);
            }
        }
        return null;
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            requestCount.incrementAndGet();
            requestMethod = exchange.getRequestMethod();
            requestPath = exchange.getRequestURI().getPath();
            requestQuery = exchange.getRequestURI().getRawQuery();
            requestHeaders = copyHeaders(exchange);
            requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);

            int status = responseStatus;
            byte[] bytes = responseBody.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        } catch (IOException e) {
            // The client may have disconnected; the recorded request still stands.
        } finally {
            exchange.close();
        }
    }

    private static Map<String, List<String>> copyHeaders(HttpExchange exchange) {
        Map<String, List<String>> copy = new LinkedHashMap<>();
        exchange.getRequestHeaders().forEach((name, values) -> copy.put(name, List.copyOf(values)));
        return copy;
    }
}
