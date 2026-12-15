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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.petergriffin.backend.prompt.Prompt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Turns a prompt into dialogue lines with the OpenCode OpenAI-compatible chat
 * API. The key, chat URL, model, timeouts and user agent come from
 * configuration; every transport or provider failure is a
 * {@link DialogueServiceException} tagged with the dialogue stage.
 */
@Service
public class DialogueService {

    private static final Logger log = LoggerFactory.getLogger(DialogueService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int CACHE_MAX_ENTRIES = 32;

    /** Exact request identity: the provider payload is built from these two strings. */
    private record CacheKey(String content, String settings) {
    }

    private final String apiKey;
    private final String chatUrl;
    private final String model;
    private final int connectTimeoutMs;
    private final int readTimeoutMs;
    private final String userAgent;
    // Bounded access-order LRU of successful dialogue results. Values are
    // immutable snapshots; every read hands out a fresh mutable copy.
    private final Map<CacheKey, List<String>> dialogueCache =
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<CacheKey, List<String>> eldest) {
                    return size() > CACHE_MAX_ENTRIES;
                }
            };

    public DialogueService(
            @Value("${app.api.opencode-key:}") String apiKey,
            @Value("${app.api.opencode-chat-url:https://opencode.ai/inference/go/openai/v1/chat/completions}") String chatUrl,
            @Value("${app.api.opencode-model:deepseek-v4.1-flash}") String model,
            @Value("${app.api.opencode-connect-timeout-ms:10000}") int connectTimeoutMs,
            @Value("${app.api.opencode-read-timeout-ms:120000}") int readTimeoutMs,
            @Value("${app.api.opencode-user-agent:peter-griffin/1.0}") String userAgent) {
        this.apiKey = apiKey;
        this.chatUrl = chatUrl;
        this.model = model;
        this.connectTimeoutMs = connectTimeoutMs;
        this.readTimeoutMs = readTimeoutMs;
        this.userAgent = userAgent;
    }

    public List<String> GenerateDialogues(Prompt prompt) throws Exception {
        if (apiKey == null || apiKey.isBlank()) {
            throw new DialogueServiceException(
                    "OPENCODE_API_KEY is not set; create a personal OpenCode API key and put it in .env");
        }

        CacheKey cacheKey = new CacheKey(prompt.getPromptContent(), prompt.getPromptSettings());
        List<String> cached = cacheGet(cacheKey);
        if (cached != null) {
            return cached;
        }

        // One session per provider request: fresh value each call, never stored or logged.
        String session = "ses_" + UUID.randomUUID().toString().replace("-", "");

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

        HttpURLConnection conn = null;
        try {
            URL url = new URL(chatUrl);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Authorization", "Bearer " + apiKey);
            conn.setRequestProperty("User-Agent", userAgent);
            conn.setRequestProperty("x-opencode-session", session);
            conn.setDoOutput(true);

            try (OutputStream os = conn.getOutputStream()) {
                byte[] input = payload.toString().getBytes(StandardCharsets.UTF_8);
                os.write(input, 0, input.length);
                os.flush();
            }

            int responseCode = conn.getResponseCode();
            String response = readBody(conn, responseCode);
            log.debug("dialogue provider returned HTTP {} ({} body chars)", responseCode, response.length());

            if (responseCode < 200 || responseCode >= 300) {
                throw new DialogueServiceException("dialogue provider " + chatUrl
                        + " returned HTTP " + responseCode + ": " + redact(response));
            }

            String content = parseContent(response);
            if (content == null || content.isBlank()) {
                throw new DialogueServiceException(
                        "dialogue provider response had no choices[0].message.content");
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
                    "dialogue provider call to " + chatUrl + " timed out: " + redact(e.getMessage()), e);
        } catch (IOException e) {
            throw new DialogueServiceException(
                    "dialogue provider call to " + chatUrl + " failed: " + redact(e.getMessage()), e);
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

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
                response.append(responseLine);
            }
        }
        return response.toString();
    }

    private String parseContent(String response) {
        JsonNode root;
        try {
            root = MAPPER.readTree(response);
        } catch (IOException e) {
            throw new DialogueServiceException(
                    "dialogue provider response was not valid JSON: " + redact(e.getMessage()), e);
        }
        JsonNode choices = root.path("choices");
        if (choices.isArray() && choices.size() > 0) {
            JsonNode contentNode = choices.get(0).path("message").path("content");
            if (contentNode.isTextual()) {
                return contentNode.asText();
            }
        }
        throw new DialogueServiceException("dialogue provider response had no choices[0].message.content");
    }

    /**
     * Masks anything that looks like the API key before it reaches an exception
     * message: the configured value itself and any {@code oc_sk_...} token.
     */
    private String redact(String text) {
        if (text == null) {
            return "";
        }
        String redacted = text;
        if (apiKey != null && !apiKey.isBlank()) {
            redacted = redacted.replace(apiKey, "[REDACTED]");
        }
        return redacted.replaceAll("oc_sk_[A-Za-z0-9_\\-]+", "oc_sk_[REDACTED]");
    }
}
