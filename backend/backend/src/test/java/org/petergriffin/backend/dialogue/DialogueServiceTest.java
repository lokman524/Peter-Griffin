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
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Network-free tests for the dialogue boundary: a JDK {@link HttpServer} on an
 * ephemeral loopback port plays the OpenCode chat provider, so the request
 * shape, the session header, the error path and the read timeout are pinned
 * without Mockito, a Spring context, or a new dependency.
 */
class DialogueServiceTest {

    private static final String CHAT_PATH = "/openai/v1/chat/completions";
    private static final String API_KEY = "test-key";
    private static final String MODEL = "test-model";
    private static final String USER_AGENT = "peter-griffin-test/1.0";
    private static final String USER_PROMPT = "Photosynthesis converts light into energy.";

    private HttpServer server;
    private String chatUrl;
    private DialogueService service;
    private Prompt prompt;

    // Recorded by the stub handler; requests are sequential, so plain fields
    // (volatile for visibility across the server thread) are enough.
    private final AtomicInteger requestCount = new AtomicInteger();
    private final List<String> sessions = Collections.synchronizedList(new ArrayList<>());
    private volatile String requestMethod;
    private volatile String requestPath;
    private volatile Map<String, List<String>> requestHeaders = Map.of();
    private volatile String requestBody;

    // Response knobs.
    private volatile int responseStatus;
    private final AtomicReference<String> responseContent = new AtomicReference<>();
    // When non-null, a 2xx answer sends this literal body instead of the content envelope.
    private final AtomicReference<String> rawResponseBody = new AtomicReference<>();
    private volatile String errorBody;
    private volatile CountDownLatch releaseResponse;

    @BeforeEach
    void startServer() throws IOException {
        responseStatus = 200;
        responseContent.set("Line one/Line two");
        rawResponseBody.set(null);
        errorBody = "";
        releaseResponse = new CountDownLatch(0); // released: answer immediately
        requestCount.set(0);
        sessions.clear();

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(CHAT_PATH, this::handle);
        server.start();
        chatUrl = "http://127.0.0.1:" + server.getAddress().getPort() + CHAT_PATH;
        service = new DialogueService(API_KEY, chatUrl, MODEL, 1000, 2000, USER_AGENT);
        prompt = new Prompt(USER_PROMPT);
    }

    @AfterEach
    void stopServer() {
        // A test that failed mid-timeout must not leave a handler parked.
        releaseResponse.countDown();
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void requestShapeIsOpenAiCompatible() throws Exception {
        List<String> lines = service.GenerateDialogues(prompt);

        assertEquals(List.of("Line one", "Line two"), lines, "stub content must be split on '/'");
        assertEquals(1, requestCount.get(), "one call must make exactly one request");
        assertEquals("POST", requestMethod);
        assertEquals(CHAT_PATH, requestPath, "the chat path must be the OpenAI-compatible one");
        assertTrue(header("Content-Type").startsWith("application/json"),
                "Content-Type was: " + header("Content-Type"));
        assertEquals("Bearer " + API_KEY, header("Authorization"));
        assertEquals(USER_AGENT, header("User-Agent"),
                "the configured user agent must be sent verbatim");
        String session = header("x-opencode-session");
        assertNotNull(session, "x-opencode-session must be present");
        assertTrue(session.startsWith("ses_"), "session header was: " + session);
    }

    @Test
    void sendsSystemThenUserMessage() throws Exception {
        service.GenerateDialogues(prompt);

        JSONObject payload = new JSONObject(requestBody);
        assertEquals(MODEL, payload.getString("model"), "the configured model must be sent");

        JSONArray messages = payload.getJSONArray("messages");
        assertEquals(2, messages.length(), "exactly a system and a user message");

        JSONObject system = messages.getJSONObject(0);
        assertEquals(Set.of("role", "content"), system.keySet(),
                "each message must be one object with role and content, not a duplicated pair");
        assertEquals("system", system.getString("role"));
        assertEquals(prompt.getPromptSettings(), system.getString("content"));

        JSONObject user = messages.getJSONObject(1);
        assertEquals(Set.of("role", "content"), user.keySet());
        assertEquals("user", user.getString("role"));
        assertTrue(user.getString("content").contains(USER_PROMPT),
                "the user message must carry the prompt content");
        assertEquals(prompt.getPromptContent(), user.getString("content"));

        assertNotEquals(system.getString("content"), user.getString("content"),
                "system and user contents must be distinct");
    }

    @Test
    void splitsResponseOnSlash() throws Exception {
        // Distinct prompts per call so each assertion exercises a provider miss.
        assertEquals(List.of("Line one", "Line two"),
                service.GenerateDialogues(new Prompt(USER_PROMPT + " split one")));

        responseContent.set("one/two/*TIME*");
        assertEquals(List.of("one", "two", "*TIME*"),
                service.GenerateDialogues(new Prompt(USER_PROMPT + " split two")));

        responseContent.set("a//b");
        assertEquals(List.of("a", "", "b"),
                service.GenerateDialogues(new Prompt(USER_PROMPT + " split three")),
                "an empty segment between two slashes is kept, as today");
    }

    @Test
    void sessionIsNewPerCall() throws Exception {
        service.GenerateDialogues(new Prompt(USER_PROMPT + " session one"));
        service.GenerateDialogues(new Prompt(USER_PROMPT + " session two"));

        assertEquals(2, requestCount.get(), "two distinct provider calls must make two requests");
        assertEquals(2, sessions.size());
        assertTrue(sessions.get(0).startsWith("ses_"), "session was: " + sessions.get(0));
        assertTrue(sessions.get(1).startsWith("ses_"), "session was: " + sessions.get(1));
        assertNotEquals(sessions.get(0), sessions.get(1), "each call must get a fresh session");
    }

    @Test
    void repeatedPromptHitsCacheAndReturnsDefensiveCopy() throws Exception {
        List<String> first = service.GenerateDialogues(prompt);
        first.add("mutated");

        responseContent.set("Other one/Other two");
        List<String> second = service.GenerateDialogues(prompt);

        assertEquals(List.of("Line one", "Line two"), second,
                "the cached result must be returned unchanged despite caller mutation");
        assertEquals(1, requestCount.get(), "a repeated prompt must not call the provider again");
        assertEquals(1, sessions.size(), "a cache hit must not open a session");
    }

    @Test
    void failedCallIsNotCached() throws Exception {
        responseStatus = 401;
        errorBody = "denied";
        assertThrows(DialogueServiceException.class, () -> service.GenerateDialogues(prompt));

        responseStatus = 200;
        responseContent.set("Recovered line");
        assertEquals(List.of("Recovered line"), service.GenerateDialogues(prompt));
        assertEquals(2, requestCount.get(), "a failure must not be served from cache");
    }

    @Test
    void cacheIsBoundedLru() throws Exception {
        responseContent.set("cached");
        for (int i = 0; i < 32; i++) {
            service.GenerateDialogues(new Prompt("cache prompt " + i));
        }
        assertEquals(32, requestCount.get(), "all 32 distinct prompts must reach the provider");

        // Touch prompt 0 so prompt 1 becomes the least recently used entry.
        assertEquals(List.of("cached"), service.GenerateDialogues(new Prompt("cache prompt 0")));
        assertEquals(32, requestCount.get(), "prompt 0 must still be cached");

        service.GenerateDialogues(new Prompt("cache prompt 32"));
        assertEquals(33, requestCount.get());

        assertEquals(List.of("cached"), service.GenerateDialogues(new Prompt("cache prompt 0")));
        assertEquals(33, requestCount.get(), "the recently used entry must remain cached");

        responseContent.set("recomputed");
        assertEquals(List.of("recomputed"), service.GenerateDialogues(new Prompt("cache prompt 1")),
                "the least recently used entry must have been evicted");
        assertEquals(34, requestCount.get());
    }

    @Test
    void non2xxThrowsWithRedactedBody() {
        responseStatus = 401;
        errorBody = "{\"error\":{\"message\":\"provider-denied for " + API_KEY + "\"}}";

        DialogueServiceException thrown = assertThrows(
                DialogueServiceException.class,
                () -> service.GenerateDialogues(prompt));

        String message = thrown.getMessage();
        assertNotNull(message);
        assertTrue(message.contains("401"), "message must name the status, was: " + message);
        assertTrue(message.contains("provider-denied"), "message must keep the body marker, was: " + message);
        assertFalse(message.contains(API_KEY), "message must never contain the key, was: " + message);
        assertEquals("dialogue", thrown.stage());
    }

    @Test
    void readTimeoutFailsFast() {
        // The stub holds the response open until the test releases it, so a
        // missing read timeout would block here instead of failing the assert.
        releaseResponse = new CountDownLatch(1);
        DialogueService slowService = new DialogueService(API_KEY, chatUrl, MODEL, 1000, 200, USER_AGENT);

        long started = System.nanoTime();
        try {
            DialogueServiceException thrown = assertThrows(
                    DialogueServiceException.class,
                    () -> slowService.GenerateDialogues(prompt));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

            assertTrue(elapsedMs < 1900, "read timeout must fail fast, took " + elapsedMs + " ms");
            assertTrue(thrown.getMessage().toLowerCase().contains("timed out"),
                    "message must name the timeout, was: " + thrown.getMessage());
            assertFalse(thrown.getMessage().contains(API_KEY),
                    "message must never contain the key, was: " + thrown.getMessage());
        } finally {
            releaseResponse.countDown();
        }
    }

    @Test
    void missingKeyFailsBeforeAnyRequest() {
        DialogueService keyless = new DialogueService("", chatUrl, MODEL, 1000, 2000, USER_AGENT);

        DialogueServiceException thrown = assertThrows(
                DialogueServiceException.class,
                () -> keyless.GenerateDialogues(prompt));

        assertTrue(thrown.getMessage().contains("OPENCODE_API_KEY"),
                "message must name the missing property, was: " + thrown.getMessage());
        assertEquals(0, requestCount.get(), "no socket may be opened without a key");
    }

    @Test
    void blankContentFailsAsProviderError() {
        // Design §7: a 200 without usable content is a dialogue failure, never an
        // empty answer line. HttpURLConnection always answers 200 here, so both
        // shapes below exercise the same 502 path.
        responseContent.set("");

        DialogueServiceException empty = assertThrows(
                DialogueServiceException.class,
                () -> service.GenerateDialogues(prompt),
                "an empty choices[0].message.content must not become an empty reel");
        assertEquals("dialogue", empty.stage());
        assertTrue(empty.getMessage().contains("choices[0].message.content"),
                "message must name the missing field, was: " + empty.getMessage());

        rawResponseBody.set("{}");

        DialogueServiceException missing = assertThrows(
                DialogueServiceException.class,
                () -> service.GenerateDialogues(prompt),
                "a 200 without choices must not become an empty reel");
        assertEquals("dialogue", missing.stage());
        assertTrue(missing.getMessage().contains("choices[0].message.content"),
                "message must name the missing field, was: " + missing.getMessage());
        assertEquals(2, requestCount.get(), "one request per call, refusal happens after the response");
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
            requestHeaders = copyHeaders(exchange);
            requestBody = readAll(exchange.getRequestBody());
            String session = header(exchange, "x-opencode-session");
            if (session != null) {
                sessions.add(session);
            }

            releaseResponse.await(3, TimeUnit.SECONDS);

            int status = responseStatus;
            String raw = rawResponseBody.get();
            String body;
            if (status < 200 || status >= 300) {
                body = errorBody;
            } else if (raw != null) {
                body = raw;
            } else {
                body = "{\"choices\":[{\"message\":{\"content\":\"" + responseContent.get()
                        .replace("\\", "\\\\").replace("\"", "\\\"") + "\"}}]}";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            // The client gave up (timeout test); the recording above still stands.
        } finally {
            exchange.close();
        }
    }

    private static Map<String, List<String>> copyHeaders(HttpExchange exchange) {
        Map<String, List<String>> copy = new LinkedHashMap<>();
        exchange.getRequestHeaders().forEach((name, values) -> copy.put(name, List.copyOf(values)));
        return copy;
    }

    private static String header(HttpExchange exchange, String name) {
        for (Map.Entry<String, List<String>> entry : exchange.getRequestHeaders().entrySet()) {
            if (entry.getKey().equalsIgnoreCase(name)) {
                return entry.getValue().isEmpty() ? null : entry.getValue().get(0);
            }
        }
        return null;
    }

    private static String readAll(InputStream stream) throws IOException {
        return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
    }
}
