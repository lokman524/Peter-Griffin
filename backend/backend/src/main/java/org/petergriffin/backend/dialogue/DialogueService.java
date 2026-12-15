package org.petergriffin.backend.dialogue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.petergriffin.backend.prompt.Prompt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Turns a prompt into dialogue lines using a configurable LLM provider
 * ({@code LLM_PROVIDER}, default OpenCode Go). Each provider has its own
 * request builder and response parser; every transport or provider failure is a
 * {@link DialogueServiceException} tagged with the dialogue stage. Provider
 * secrets are redacted from exception text and never logged.
 */
@Service
public class DialogueService {

    private static final Logger log = LoggerFactory.getLogger(DialogueService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int CACHE_MAX_ENTRIES = 32;
    private static final int DEFAULT_MAX_TOKENS = 2048;
    private static final int MAX_ERROR_BODY_CHARS = 4000;
    private static final int MAX_RESPONSE_CHARS = 1_000_000;

    private static final String DEFAULT_USER_AGENT = "peter-griffin/1.0";
    private static final String DEFAULT_OPENCODE_CHAT_URL =
            "https://opencode.ai/inference/go/openai/v1/chat/completions";
    private static final String DEFAULT_OPENCODE_MODEL = "deepseek-v4.1-flash";
    private static final String DEFAULT_OPENAI_CHAT_URL = "https://api.openai.com/v1/chat/completions";
    private static final String DEFAULT_OPENAI_MODEL = "gpt-4o-mini";
    private static final String DEFAULT_ANTHROPIC_MODEL = "claude-sonnet-4-5";
    private static final String DEFAULT_ANTHROPIC_BASE_URL = "https://api.anthropic.com/v1";
    private static final String DEFAULT_ANTHROPIC_VERSION = "2023-06-01";
    private static final String DEFAULT_GEMINI_MODEL = "gemini-2.5-flash";
    private static final String DEFAULT_GEMINI_BASE_URL =
            "https://generativelanguage.googleapis.com/v1beta/models";
    private static final String DEFAULT_AZURE_OPENAI_API_VERSION = "2024-10-21";

    // Generic token patterns redacted from any provider error body or message.
    private static final Pattern OC_SK_PATTERN =
            Pattern.compile("(?<![A-Za-z0-9])oc_sk_[A-Za-z0-9_\\-]+");
    private static final Pattern SK_ANT_PATTERN =
            Pattern.compile("(?<![A-Za-z0-9])sk-ant-[A-Za-z0-9_\\-]+");
    private static final Pattern SK_PATTERN =
            Pattern.compile("(?<![A-Za-z0-9])sk-(?!ant-)[A-Za-z0-9_\\-]+");
    private static final Pattern AIZA_PATTERN =
            Pattern.compile("(?<![A-Za-z0-9])AIza[A-Za-z0-9_\\-]+");
    private static final Pattern GSK_PATTERN =
            Pattern.compile("(?<![A-Za-z0-9])gsk_[A-Za-z0-9_\\-]+");
    private static final Pattern XAI_PATTERN =
            Pattern.compile("(?<![A-Za-z0-9])xai-[A-Za-z0-9_\\-]+");
    private static final Pattern BEARER_PATTERN =
            Pattern.compile("(?i)Bearer\\s+[A-Za-z0-9._~+/\\-=]+");

    /** Shared transport settings and per-provider configuration. */
    public record Config(
            String provider,
            int connectTimeoutMs,
            int readTimeoutMs,
            String userAgent,
            int maxTokens,
            OpenCodeConfig opencode,
            OpenAiConfig openai,
            AnthropicConfig anthropic,
            GeminiConfig gemini,
            AzureOpenAiConfig azureOpenAi) {

        public Config {
            provider = provider == null ? "" : provider;
        }
    }

    public record OpenCodeConfig(String apiKey, String chatUrl, String model) {
    }

    public record OpenAiConfig(String apiKey, String chatUrl, String model) {
    }

    public record AnthropicConfig(String apiKey, String model, String baseUrl, String version) {
    }

    public record GeminiConfig(String apiKey, String googleApiKey, String model, String baseUrl) {
    }

    public record AzureOpenAiConfig(String apiKey, String endpoint, String deployment, String apiVersion) {
    }

    /** Exact request identity: the provider payload is built from these two strings. */
    private record CacheKey(String content, String settings) {
    }

    /** A fully prepared provider HTTP call; building it validates all required config. */
    private record ProviderCall(
            String url,
            JSONObject payload,
            Map<String, String> headers,
            ResponseContentParser parser,
            String missingContentMessage,
            String apiKey) {
    }

    @FunctionalInterface
    private interface ResponseContentParser {
        String parse(JsonNode root);
    }

    private final Config config;
    // Bounded access-order LRU of successful dialogue results. Values are
    // immutable snapshots; every read hands out a fresh mutable copy.
    private final Map<CacheKey, List<String>> dialogueCache =
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<CacheKey, List<String>> eldest) {
                    return size() > CACHE_MAX_ENTRIES;
                }
            };

    /**
     * Backwards-compatible OpenCode constructor used by existing callers and
     * tests; keeps the default provider behavior unchanged.
     */
    public DialogueService(
            String apiKey,
            String chatUrl,
            String model,
            int connectTimeoutMs,
            int readTimeoutMs,
            String userAgent) {
        this(new Config(
                LlmProvider.OPENCODE.id(),
                connectTimeoutMs,
                readTimeoutMs,
                userAgent,
                DEFAULT_MAX_TOKENS,
                new OpenCodeConfig(apiKey, chatUrl, model),
                new OpenAiConfig("", DEFAULT_OPENAI_CHAT_URL, DEFAULT_OPENAI_MODEL),
                new AnthropicConfig("", DEFAULT_ANTHROPIC_MODEL, DEFAULT_ANTHROPIC_BASE_URL,
                        DEFAULT_ANTHROPIC_VERSION),
                new GeminiConfig("", "", DEFAULT_GEMINI_MODEL, DEFAULT_GEMINI_BASE_URL),
                new AzureOpenAiConfig("", "", "", DEFAULT_AZURE_OPENAI_API_VERSION)));
    }

    public DialogueService(Config config) {
        this.config = config;
    }

    @Autowired
    public DialogueService(
            @Value("${app.api.llm-provider:opencode}") String provider,
            @Value("${app.api.opencode-connect-timeout-ms:10000}") int connectTimeoutMs,
            @Value("${app.api.opencode-read-timeout-ms:120000}") int readTimeoutMs,
            @Value("${app.api.opencode-user-agent:peter-griffin/1.0}") String userAgent,
            @Value("${app.api.llm-max-tokens:2048}") int maxTokens,
            @Value("${app.api.opencode-key:}") String opencodeApiKey,
            @Value("${app.api.opencode-chat-url:https://opencode.ai/inference/go/openai/v1/chat/completions}") String opencodeChatUrl,
            @Value("${app.api.opencode-model:deepseek-v4.1-flash}") String opencodeModel,
            @Value("${app.api.openai-key:}") String openaiApiKey,
            @Value("${app.api.openai-chat-url:https://api.openai.com/v1/chat/completions}") String openaiChatUrl,
            @Value("${app.api.openai-model:gpt-4o-mini}") String openaiModel,
            @Value("${app.api.anthropic-key:}") String anthropicApiKey,
            @Value("${app.api.anthropic-model:claude-sonnet-4-5}") String anthropicModel,
            @Value("${app.api.anthropic-base-url:https://api.anthropic.com/v1}") String anthropicBaseUrl,
            @Value("${app.api.anthropic-version:2023-06-01}") String anthropicVersion,
            @Value("${app.api.gemini-key:}") String geminiApiKey,
            @Value("${app.api.google-api-key:}") String googleApiKey,
            @Value("${app.api.gemini-model:gemini-2.5-flash}") String geminiModel,
            @Value("${app.api.gemini-base-url:https://generativelanguage.googleapis.com/v1beta/models}") String geminiBaseUrl,
            @Value("${app.api.azure-openai-key:}") String azureOpenAiApiKey,
            @Value("${app.api.azure-openai-endpoint:}") String azureOpenAiEndpoint,
            @Value("${app.api.azure-openai-deployment:}") String azureOpenAiDeployment,
            @Value("${app.api.azure-openai-api-version:2024-10-21}") String azureOpenAiApiVersion) {
        this(new Config(
                provider,
                connectTimeoutMs,
                readTimeoutMs,
                userAgent,
                maxTokens,
                new OpenCodeConfig(opencodeApiKey, opencodeChatUrl, opencodeModel),
                new OpenAiConfig(openaiApiKey, openaiChatUrl, openaiModel),
                new AnthropicConfig(anthropicApiKey, anthropicModel, anthropicBaseUrl, anthropicVersion),
                new GeminiConfig(geminiApiKey, googleApiKey, geminiModel, geminiBaseUrl),
                new AzureOpenAiConfig(azureOpenAiApiKey, azureOpenAiEndpoint, azureOpenAiDeployment,
                        azureOpenAiApiVersion)));
    }

    public List<String> GenerateDialogues(Prompt prompt) throws Exception {
        LlmProvider provider = LlmProvider.parse(config.provider());
        // Validates required keys/endpoints and builds the payload before the
        // cache or any socket is touched, so config errors never make a request.
        ProviderCall call = buildProviderCall(provider, prompt);

        CacheKey cacheKey = new CacheKey(prompt.getPromptContent(), prompt.getPromptSettings());
        List<String> cached = cacheGet(cacheKey);
        if (cached != null) {
            return cached;
        }

        HttpURLConnection conn = null;
        try {
            URL url = new URL(call.url());
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(config.connectTimeoutMs());
            conn.setReadTimeout(config.readTimeoutMs());
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", defaultIfBlank(config.userAgent(), DEFAULT_USER_AGENT));
            for (Map.Entry<String, String> header : call.headers().entrySet()) {
                conn.setRequestProperty(header.getKey(), header.getValue());
            }
            if (provider == LlmProvider.OPENCODE) {
                // One session per provider request: fresh value each call, never stored or logged.
                String session = "ses_" + UUID.randomUUID().toString().replace("-", "");
                conn.setRequestProperty("x-opencode-session", session);
            }
            conn.setDoOutput(true);

            try (OutputStream os = conn.getOutputStream()) {
                byte[] input = call.payload().toString().getBytes(StandardCharsets.UTF_8);
                os.write(input, 0, input.length);
                os.flush();
            }

            int responseCode = conn.getResponseCode();
            String response = readBody(conn, responseCode);
            log.debug("dialogue provider {} returned HTTP {} ({} body chars)",
                    provider.id(), responseCode, response.length());

            if (responseCode < 200 || responseCode >= 300) {
                throw new DialogueServiceException("dialogue provider " + call.url()
                        + " returned HTTP " + responseCode + ": " + redactAndCap(response, call.apiKey()));
            }

            String content = parseContent(response, call);
            if (content == null || content.isBlank()) {
                throw new DialogueServiceException(call.missingContentMessage());
            }

            List<String> lines = new ArrayList<>(Arrays.asList(content.split("/")));
            // Only successful provider results are cached; every failure above
            // throws before reaching here.
            cachePut(cacheKey, lines);
            return new ArrayList<>(lines);
        } catch (DialogueServiceException e) {
            throw e;
        } catch (SocketTimeoutException e) {
            throw new DialogueServiceException(
                    "dialogue provider call to " + call.url() + " timed out: "
                            + redact(e.getMessage(), call.apiKey()), e);
        } catch (IOException e) {
            throw new DialogueServiceException(
                    "dialogue provider call to " + call.url() + " failed: "
                            + redact(e.getMessage(), call.apiKey()), e);
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    // ---- Provider request builders -------------------------------------

    private ProviderCall buildProviderCall(LlmProvider provider, Prompt prompt) {
        return switch (provider) {
            case OPENCODE -> openCodeCall(prompt);
            case OPENAI -> openAiCall(prompt);
            case ANTHROPIC -> anthropicCall(prompt);
            case GEMINI -> geminiCall(prompt);
            case AZURE_OPENAI -> azureOpenAiCall(prompt);
        };
    }

    private ProviderCall openCodeCall(Prompt prompt) {
        OpenCodeConfig cfg = config.opencode();
        String key = requireKey(cfg == null ? "" : cfg.apiKey(),
                "OPENCODE_API_KEY is not set; LLM_PROVIDER=opencode requires a personal OpenCode API key in .env");
        String url = defaultIfBlank(cfg == null ? "" : cfg.chatUrl(), DEFAULT_OPENCODE_CHAT_URL);
        String model = defaultIfBlank(cfg == null ? "" : cfg.model(), DEFAULT_OPENCODE_MODEL);
        return new ProviderCall(
                url,
                openAiChatPayload(model, prompt),
                Map.of("Authorization", "Bearer " + key),
                this::parseOpenAiContent,
                "dialogue provider response had no choices[0].message.content",
                key);
    }

    private ProviderCall openAiCall(Prompt prompt) {
        OpenAiConfig cfg = config.openai();
        String key = requireKey(cfg == null ? "" : cfg.apiKey(),
                "OPENAI_API_KEY is not set; LLM_PROVIDER=openai requires an OpenAI-compatible API key in .env");
        String url = defaultIfBlank(cfg == null ? "" : cfg.chatUrl(), DEFAULT_OPENAI_CHAT_URL);
        String model = defaultIfBlank(cfg == null ? "" : cfg.model(), DEFAULT_OPENAI_MODEL);
        return new ProviderCall(
                url,
                openAiChatPayload(model, prompt),
                Map.of("Authorization", "Bearer " + key),
                this::parseOpenAiContent,
                "dialogue provider response had no choices[0].message.content",
                key);
    }

    private ProviderCall anthropicCall(Prompt prompt) {
        AnthropicConfig cfg = config.anthropic();
        String key = requireKey(cfg == null ? "" : cfg.apiKey(),
                "ANTHROPIC_API_KEY is not set; LLM_PROVIDER=anthropic requires an Anthropic API key in .env");
        String model = defaultIfBlank(cfg == null ? "" : cfg.model(), DEFAULT_ANTHROPIC_MODEL);
        String baseUrl = stripTrailingSlashes(
                defaultIfBlank(cfg == null ? "" : cfg.baseUrl(), DEFAULT_ANTHROPIC_BASE_URL));
        String version = defaultIfBlank(cfg == null ? "" : cfg.version(), DEFAULT_ANTHROPIC_VERSION);

        JSONObject payload = new JSONObject();
        payload.put("model", model);
        payload.put("max_tokens", maxTokens());
        payload.put("system", prompt.getPromptSettings());
        JSONArray messages = new JSONArray();
        JSONObject userMessage = new JSONObject();
        userMessage.put("role", "user");
        userMessage.put("content", prompt.getPromptContent());
        messages.put(userMessage);
        payload.put("messages", messages);

        return new ProviderCall(
                baseUrl + "/messages",
                payload,
                Map.of(
                        "x-api-key", key,
                        "anthropic-version", version),
                this::parseAnthropicContent,
                "dialogue provider response had no content text blocks",
                key);
    }

    private ProviderCall geminiCall(Prompt prompt) {
        GeminiConfig cfg = config.gemini();
        String geminiKey = cfg == null ? "" : cfg.apiKey();
        String googleKey = cfg == null ? "" : cfg.googleApiKey();
        String key = !isBlank(geminiKey) ? geminiKey : googleKey;
        if (isBlank(key)) {
            throw new DialogueServiceException(
                    "GEMINI_API_KEY (or GOOGLE_API_KEY) is not set; "
                            + "LLM_PROVIDER=gemini requires a Google Gemini API key in .env");
        }
        String model = defaultIfBlank(cfg == null ? "" : cfg.model(), DEFAULT_GEMINI_MODEL).trim();
        if (model.startsWith("models/")) {
            model = model.substring("models/".length());
        }
        String baseUrl = stripTrailingSlashes(
                defaultIfBlank(cfg == null ? "" : cfg.baseUrl(), DEFAULT_GEMINI_BASE_URL));
        String url = baseUrl + "/" + model + ":generateContent";

        JSONObject payload = new JSONObject();
        JSONObject systemInstruction = new JSONObject();
        JSONArray systemParts = new JSONArray();
        JSONObject systemPart = new JSONObject();
        systemPart.put("text", prompt.getPromptSettings());
        systemParts.put(systemPart);
        systemInstruction.put("parts", systemParts);
        payload.put("system_instruction", systemInstruction);

        JSONArray contents = new JSONArray();
        JSONObject userContent = new JSONObject();
        userContent.put("role", "user");
        JSONArray userParts = new JSONArray();
        JSONObject userPart = new JSONObject();
        userPart.put("text", prompt.getPromptContent());
        userParts.put(userPart);
        userContent.put("parts", userParts);
        contents.put(userContent);
        payload.put("contents", contents);

        JSONObject generationConfig = new JSONObject();
        generationConfig.put("maxOutputTokens", maxTokens());
        payload.put("generationConfig", generationConfig);

        return new ProviderCall(
                url,
                payload,
                Map.of("x-goog-api-key", key),
                root -> parseGeminiContent(root, key),
                "dialogue provider response had no candidates[0].content.parts text",
                key);
    }

    private ProviderCall azureOpenAiCall(Prompt prompt) {
        AzureOpenAiConfig cfg = config.azureOpenAi();
        String key = requireKey(cfg == null ? "" : cfg.apiKey(),
                "AZURE_OPENAI_API_KEY is not set; LLM_PROVIDER=azure-openai requires an Azure OpenAI API key in .env");
        String endpoint = requireKey(cfg == null ? "" : cfg.endpoint(),
                "AZURE_OPENAI_ENDPOINT is not set; LLM_PROVIDER=azure-openai requires an endpoint "
                        + "such as https://RESOURCE.openai.azure.com");
        String deployment = requireKey(cfg == null ? "" : cfg.deployment(),
                "AZURE_OPENAI_DEPLOYMENT is not set; LLM_PROVIDER=azure-openai requires a deployment name");
        String apiVersion = defaultIfBlank(
                cfg == null ? "" : cfg.apiVersion(), DEFAULT_AZURE_OPENAI_API_VERSION);
        String url = stripTrailingSlashes(endpoint.trim())
                + "/openai/deployments/" + deployment.trim()
                + "/chat/completions?api-version=" + apiVersion.trim();

        return new ProviderCall(
                url,
                openAiChatPayload(deployment.trim(), prompt),
                Map.of("api-key", key),
                this::parseOpenAiContent,
                "dialogue provider response had no choices[0].message.content",
                key);
    }

    private JSONObject openAiChatPayload(String model, Prompt prompt) {
        JSONObject payload = new JSONObject();
        payload.put("model", model);
        JSONArray messages = new JSONArray();
        JSONObject systemMessage = new JSONObject();
        systemMessage.put("role", "system");
        systemMessage.put("content", prompt.getPromptSettings());
        messages.put(systemMessage);
        JSONObject userMessage = new JSONObject();
        userMessage.put("role", "user");
        userMessage.put("content", prompt.getPromptContent());
        messages.put(userMessage);
        payload.put("messages", messages);
        return payload;
    }

    // ---- Response parsing ----------------------------------------------

    private String parseContent(String response, ProviderCall call) {
        JsonNode root;
        try {
            root = MAPPER.readTree(response);
        } catch (IOException e) {
            throw new DialogueServiceException(
                    "dialogue provider response was not valid JSON: " + redact(e.getMessage(), call.apiKey()), e);
        }
        return call.parser().parse(root);
    }

    private String parseOpenAiContent(JsonNode root) {
        JsonNode choices = root.path("choices");
        if (choices.isArray() && choices.size() > 0) {
            JsonNode contentNode = choices.get(0).path("message").path("content");
            if (contentNode.isTextual()) {
                return contentNode.asText();
            }
            if (contentNode.isArray()) {
                StringBuilder text = new StringBuilder();
                for (JsonNode part : contentNode) {
                    if (part.isTextual()) {
                        text.append(part.asText());
                    } else if (part.path("text").isTextual()) {
                        text.append(part.path("text").asText());
                    }
                }
                return text.toString();
            }
        }
        throw new DialogueServiceException("dialogue provider response had no choices[0].message.content");
    }

    private String parseAnthropicContent(JsonNode root) {
        JsonNode content = root.path("content");
        if (content.isArray()) {
            StringBuilder text = new StringBuilder();
            boolean foundTextBlock = false;
            for (JsonNode block : content) {
                JsonNode textNode = block.path("text");
                if (textNode.isTextual()) {
                    text.append(textNode.asText());
                    foundTextBlock = true;
                }
            }
            if (foundTextBlock) {
                return text.toString();
            }
        }
        throw new DialogueServiceException("dialogue provider response had no content text blocks");
    }

    private String parseGeminiContent(JsonNode root, String apiKey) {
        JsonNode blockReason = root.path("promptFeedback").path("blockReason");
        if (blockReason.isTextual() && !blockReason.asText().isBlank()) {
            throw new DialogueServiceException(
                    "dialogue provider response was blocked: " + redact(blockReason.asText(), apiKey));
        }
        JsonNode candidates = root.path("candidates");
        if (candidates.isArray() && candidates.size() > 0) {
            JsonNode parts = candidates.get(0).path("content").path("parts");
            if (parts.isArray()) {
                StringBuilder text = new StringBuilder();
                for (JsonNode part : parts) {
                    JsonNode textNode = part.path("text");
                    if (textNode.isTextual()) {
                        text.append(textNode.asText());
                    }
                }
                return text.toString();
            }
        }
        throw new DialogueServiceException(
                "dialogue provider response had no candidates[0].content.parts text");
    }

    // ---- Cache ---------------------------------------------------------

    /** Returns a fresh copy of a cached line list, or null on a miss. */
    private List<String> cacheGet(CacheKey key) {
        synchronized (dialogueCache) {
            List<String> cached = dialogueCache.get(key);
            return cached == null ? null : new ArrayList<>(cached);
        }
    }

    /** Stores an immutable snapshot; never logs the key or prompt content. */
    private void cachePut(CacheKey key, List<String> lines) {
        List<String> snapshot = List.copyOf(lines);
        synchronized (dialogueCache) {
            dialogueCache.put(key, snapshot);
        }
    }

    // ---- Transport / redaction helpers ---------------------------------

    private String readBody(HttpURLConnection conn, int responseCode) throws IOException {
        InputStream stream = responseCode >= 200 && responseCode < 300
                ? conn.getInputStream()
                : conn.getErrorStream();
        if (stream == null) {
            return "";
        }
        StringBuilder response = new StringBuilder();
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String responseLine;
            while ((responseLine = br.readLine()) != null) {
                if (response.length() + responseLine.length() > MAX_RESPONSE_CHARS) {
                    int remaining = Math.max(0, MAX_RESPONSE_CHARS - response.length());
                    response.append(responseLine, 0, Math.min(remaining, responseLine.length()));
                    response.append("...[truncated]");
                    break;
                }
                response.append(responseLine);
            }
        }
        return response.toString();
    }

    /**
     * Masks the configured active key, common provider token patterns and
     * {@code Bearer <token>} values before an error body reaches an exception
     * message, then caps very large bodies. Ordinary prose is left intact.
     */
    private String redactAndCap(String body, String activeKey) {
        String redacted = redact(body, activeKey);
        if (redacted.length() <= MAX_ERROR_BODY_CHARS) {
            return redacted;
        }
        return redacted.substring(0, MAX_ERROR_BODY_CHARS) + "... [truncated]";
    }

    private String redact(String text, String activeKey) {
        if (text == null) {
            return "";
        }
        String redacted = text;
        // Replace the exact configured key first: a key containing characters
        // outside a token pattern (for example a dot in `sk-abc.def`) would
        // otherwise be partially rewritten and leak its tail.
        if (activeKey != null && !activeKey.isBlank()) {
            redacted = redacted.replace(activeKey, "[REDACTED]");
        }
        redacted = OC_SK_PATTERN.matcher(redacted).replaceAll("oc_sk_[REDACTED]");
        redacted = SK_ANT_PATTERN.matcher(redacted).replaceAll("sk-ant-[REDACTED]");
        redacted = SK_PATTERN.matcher(redacted).replaceAll("sk-[REDACTED]");
        redacted = AIZA_PATTERN.matcher(redacted).replaceAll("AIza[REDACTED]");
        redacted = GSK_PATTERN.matcher(redacted).replaceAll("gsk_[REDACTED]");
        redacted = XAI_PATTERN.matcher(redacted).replaceAll("xai-[REDACTED]");
        redacted = BEARER_PATTERN.matcher(redacted).replaceAll("Bearer [REDACTED]");
        return redacted;
    }

    private int maxTokens() {
        return config.maxTokens() > 0 ? config.maxTokens() : DEFAULT_MAX_TOKENS;
    }

    private static String requireKey(String value, String message) {
        if (isBlank(value)) {
            throw new DialogueServiceException(message);
        }
        return value;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String defaultIfBlank(String value, String fallback) {
        return isBlank(value) ? fallback : value.trim();
    }

    private static String stripTrailingSlashes(String value) {
        String result = value.trim();
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }
}
