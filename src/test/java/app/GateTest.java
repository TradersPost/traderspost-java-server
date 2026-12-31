package app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.traderspost.OAuth;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class GateTest {
    private static final String HERE = "http://server.test";
    private static final String CLIENT = "com.example.app://signed-in";
    private static final String VERIFIER = "v".repeat(43);
    private static final String ACCOUNT = """
        {"id": "00000000-0000-4000-b000-000000000001", "name": "Test account", "status": "paid", "timezone": "America/New_York", "is_active": true}""";
    private static final ObjectMapper JSON = new ObjectMapper();

    private record Call(String path, String query, String authorization, String idempotencyKey, String body) {}

    /** Answers as TradersPost does. Each sign-in and each renewal gives new tokens, and a refresh token works once. */
    private static final class FakeTradersPost {
        final List<Call> calls = new CopyOnWriteArrayList<>();
        final AtomicInteger count = new AtomicInteger();
        final Set<String> refreshTokens = ConcurrentHashMap.newKeySet();
        final HttpServer server;
        final String address;
        volatile int lasts = 3600;
        volatile boolean answers = true;
        volatile boolean ended;

        FakeTradersPost() throws IOException {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            server.createContext("/", this::handle);
            server.start();
            address = "http://127.0.0.1:" + server.getAddress().getPort();
        }

        private void handle(HttpExchange exchange) throws IOException {
            // Closed without an answer, the connection breaks after the request arrived.
            try (exchange) {
                var uri = exchange.getRequestURI();
                var headers = exchange.getRequestHeaders();
                var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                calls.add(new Call(uri.getRawPath(), uri.getRawQuery(), headers.getFirst("Authorization"), headers.getFirst("Idempotency-Key"), body));
                switch (uri.getRawPath()) {
                    case "/.well-known/oauth-authorization-server" -> answer(exchange, 200, """
                        {"issuer": "@", "authorization_endpoint": "@/oauth/authorize", "token_endpoint": "@/oauth/token",
                        "registration_endpoint": "@/oauth/register", "revocation_endpoint": "@/oauth/revoke"}""".replace("@", address));
                    case "/oauth/register" -> answer(exchange, 201, "{\"client_id\": \"tp-app\"}");
                    case "/oauth/token" -> token(exchange, values(body));
                    case "/oauth/revoke" -> answer(exchange, 200, "{}");
                    default -> call(exchange, uri);
                }
            }
        }

        private void token(HttpExchange exchange, Map<String, String> sent) throws IOException {
            if (!answers) {
                return;
            }
            if (sent.get("grant_type").equals("refresh_token")) {
                if (!refreshTokens.remove(sent.get("refresh_token"))) {
                    answer(exchange, 400, "{\"error\": \"invalid_grant\"}");
                    return;
                }
            }
            var number = count.incrementAndGet();
            refreshTokens.add("refresh-" + number);
            answer(exchange, 200, """
                {"access_token": "access-%d", "refresh_token": "refresh-%d", "token_type": "Bearer", "expires_in": %d, "scope": "read:account"}"""
                .formatted(number, number, lasts));
        }

        private void call(HttpExchange exchange, URI uri) throws IOException {
            if (!answers) {
                return;
            }
            if (ended) {
                exchange.getResponseHeaders().set("Content-Type", "application/problem+json");
                answer(exchange, 401, """
                    {"type": "about:blank", "title": "Unauthorized", "status": 401, "code": "unauthorized", "detail": "Over."}""");
            } else {
                answer(exchange, 200, uri.getRawPath().equals("/v1/account") ? ACCOUNT : "{}");
            }
        }

        private static void answer(HttpExchange exchange, int status, String text) throws IOException {
            var body = text.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().putIfAbsent("Content-Type", List.of("application/json"));
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
        }

        List<Call> to(String path) {
            return calls.stream().filter(call -> call.path.equals(path)).toList();
        }
    }

    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private FakeTradersPost fake;
    private App app;
    private HttpServer server;

    @BeforeEach
    void start() throws IOException {
        fake = new FakeTradersPost();
        app = new App(fake.address, HERE, List.of(CLIENT, "http://localhost/"));
        server = app.start(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
    }

    @AfterEach
    void stop() {
        server.stop(0);
        fake.server.stop(0);
        http.close();
    }

    private HttpRequest request(String method, String path, String token, String body, String... headers) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path))
            .method(method, BodyPublishers.ofString(body))
            .header("Authorization", "Bearer " + token);
        if (headers.length > 0) {
            request.headers(headers);
        }

        return request.build();
    }

    private HttpResponse<String> send(String method, String path, String token, String body, String... headers) throws IOException, InterruptedException {
        return http.send(request(method, path, token, body, headers), BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path, String token) throws IOException, InterruptedException {
        return send("GET", path, token, "");
    }

    private static Map<String, String> values(String encoded) {
        return Arrays.stream(encoded.split("&"))
            .map(one -> one.split("=", 2))
            .collect(Collectors.toMap(one -> one[0], one -> URLDecoder.decode(one[1], StandardCharsets.UTF_8)));
    }

    private static String encoded(Map<String, String> values) {
        return values.entrySet().stream()
            .map(one -> one.getKey() + "=" + URLEncoder.encode(one.getValue(), StandardCharsets.UTF_8))
            .collect(Collectors.joining("&"));
    }

    private static Map<String, String> query(HttpResponse<?> answer) {
        return values(URI.create(answer.headers().firstValue("Location").orElseThrow()).getRawQuery());
    }

    private static JsonNode json(HttpResponse<String> answer) throws IOException {
        return JSON.readTree(answer.body());
    }

    private HttpResponse<String> ask(String address, String scope) throws IOException, InterruptedException {
        return get("/oauth/authorize?" + encoded(Map.of(
            "redirect_uri", address,
            "state", "mine",
            "scope", scope,
            "code_challenge", OAuth.codeChallenge(VERIFIER),
            "code_challenge_method", "S256")), "");
    }

    private HttpResponse<String> comeBack(String name, String value) throws IOException, InterruptedException {
        var state = query(ask(CLIENT, "read:account")).get("state");

        return get("/oauth/back?" + encoded(Map.of("state", state, "iss", fake.address, name, value)), "");
    }

    private HttpResponse<String> take(String code, String verifier) throws IOException, InterruptedException {
        return send("POST", "/oauth/token", "", encoded(Map.of("code", code, "redirect_uri", CLIENT, "code_verifier", verifier)));
    }

    private String signIn() throws IOException, InterruptedException {
        return json(take(query(comeBack("code", "tp-code")).get("code"), VERIFIER)).get("access_token").asText();
    }

    private Set<String> tokensSent() {
        return fake.to("/v1/account").stream().map(Call::authorization).collect(Collectors.toSet());
    }

    @Test
    void theClientGetsATokenOfThisServerAndNeverOneOfTradersPost() throws Exception {
        var back = comeBack("code", "tp-code");
        assertTrue(back.headers().firstValue("Location").orElseThrow().startsWith(CLIENT + "?"));
        assertEquals("mine", query(back).get("state"));
        assertEquals(HERE, query(back).get("iss"));
        var answer = take(query(back).get("code"), VERIFIER);
        assertFalse(answer.body().contains("access-1") || answer.body().contains("refresh"));

        var token = json(answer).get("access_token").asText();
        assertEquals(ACCOUNT, get("/v1/account", token).body());
        assertEquals("{\"hello\":\"Test account\"}", get("/hello", token).body());
        assertEquals(Set.of("Bearer access-1"), tokensSent());
    }

    @Test
    void aSignInOnlyGoesBackToTheClient() throws Exception {
        for (var address : List.of("https://evil.test/", "com.example.app://other", "http://localhost.evil.test/", "http://localhost/x", "")) {
            assertEquals(400, ask(address, "read:account").statusCode(), address);
        }
        assertEquals(302, ask("http://localhost:8081", "read:account").statusCode());
    }

    @Test
    void itNeverAsksForRealMoney() throws Exception {
        var asked = query(ask(CLIENT, "read:account write:trading:live write:trading:paper"));
        assertEquals("read:account write:trading:paper", asked.get("scope"));
    }

    @Test
    void aCodeWorksOnceAndOnlyForWhoAsked() throws Exception {
        assertEquals("{\"error\":\"invalid_grant\"}", take(query(comeBack("code", "tp-code")).get("code"), "w".repeat(43)).body());
        var code = query(comeBack("code", "tp-code")).get("code");
        assertEquals(200, take(code, VERIFIER).statusCode());
        assertEquals(400, take(code, VERIFIER).statusCode());
    }

    @Test
    void thePersonCanSayNo() throws Exception {
        assertEquals("access_denied", query(comeBack("error", "access_denied")).get("error"));
        assertEquals(400, get("/oauth/back?state=invented&code=x", "").statusCode());
    }

    @Test
    void aSignInWithoutAnAnswerGoesBackToTheClient() throws Exception {
        fake.answers = false;
        assertEquals("server_error", query(comeBack("code", "tp-code")).get("error"));
    }

    @Test
    void onlyAllowedCallsArePassedOn() throws Exception {
        assertEquals(401, get("/v1/account", "").statusCode());
        assertEquals(401, get("/hello", "invented").statusCode());
        var token = signIn();
        var path = "/v1/connection-accounts/abc/positions/BTC%2FUSD";
        assertEquals(200, get(path + "?cursor=a%2Fb&limit=5", token).statusCode());
        assertEquals("cursor=a%2Fb&limit=5", fake.to(path).getFirst().query);
        var before = fake.calls.size();
        for (var call : List.of("POST /v1/connection-accounts/abc/orders", "DELETE /v1/strategies/abc", "GET /v1/%2e%2e/oauth/token", "GET /v1//evil")) {
            var parts = call.split(" ");
            assertEquals(403, send(parts[0], parts[1], token, "").statusCode(), call);
        }
        assertEquals(before, fake.calls.size());
    }

    @Test
    void aCallIsSentOnceEvenWithoutAnAnswer() throws Exception {
        app.gate.allowed = List.of(new Gate.Allowed("POST", "/v1/orders"), new Gate.Allowed("GET", "/v1/orders"));
        var token = signIn();
        fake.answers = false;
        // Java would repeat a GET.
        for (var method : List.of("POST", "GET")) {
            fake.calls.clear();
            var answer = send(method, "/v1/orders", token, "{\"symbol\": \"AAPL\"}", "Idempotency-Key", "one");
            assertEquals(504, answer.statusCode());
            assertEquals("no_answer", json(answer).get("code").asText());
            assertEquals(List.of(new Call("/v1/orders", null, "Bearer access-1", "one", "{\"symbol\": \"AAPL\"}")), fake.calls, method);
        }
        assertEquals(502, get("/hello", token).statusCode());
        assertEquals(1, fake.to("/v1/account").size());
    }

    @Test
    void callsThatComeTogetherShareOneRenewal() throws Exception {
        fake.lasts = 30;
        var token = signIn();
        fake.lasts = 3600;
        var answers = IntStream.range(0, 5)
            .mapToObj(number -> http.sendAsync(request("GET", number % 2 == 0 ? "/v1/account" : "/hello", token, ""), BodyHandlers.ofString()))
            .toList();
        assertEquals(List.of(200, 200, 200, 200, 200), answers.stream().map(CompletableFuture::join).map(HttpResponse::statusCode).toList());
        assertEquals(2, fake.to("/oauth/token").size());
        assertEquals(Set.of("Bearer access-2"), tokensSent());
    }

    @Test
    void aRefreshTokenIsNeverSentTwice() throws Exception {
        fake.lasts = 30;
        var token = signIn();
        fake.answers = false;
        assertEquals(504, get("/v1/account", token).statusCode());
        fake.answers = true;
        assertEquals(401, get("/v1/account", token).statusCode());
        assertEquals(401, get("/hello", token).statusCode());
        assertEquals(2, fake.to("/oauth/token").size());
    }

    @Test
    void aRefusedRenewalEndsTheSignIn() throws Exception {
        fake.lasts = 30;
        for (var path : List.of("/hello", "/v1/account")) {
            var token = signIn();
            fake.refreshTokens.clear();
            assertEquals(401, get(path, token).statusCode(), path);
        }
        assertEquals(List.of(), fake.to("/v1/account"));
    }

    @Test
    void signingOutEndsItAtTradersPostToo() throws Exception {
        var token = signIn();
        assertEquals(200, send("POST", "/oauth/revoke", "", "token=" + token).statusCode());
        assertTrue(fake.to("/oauth/revoke").getFirst().body.contains("refresh-1"));
        assertEquals(401, get("/v1/account", token).statusCode());
    }

    @Test
    void whatTradersPostRefusesIsRefusedHereToo() throws Exception {
        var token = signIn();
        fake.ended = true;
        for (var path : List.of("/hello", "/v1/account")) {
            var answer = get(path, token);
            assertEquals(401, answer.statusCode(), path);
            assertEquals("application/problem+json", answer.headers().firstValue("Content-Type").orElseThrow(), path);
        }
    }

    @Test
    void itRegistersAgainBeforeTradersPostForgetsIt() throws Exception {
        signIn();
        signIn();
        assertEquals(1, fake.to("/oauth/register").size());
        app.gate.registeredFor = Duration.ofSeconds(-1);
        signIn();
        signIn();
        assertEquals(2, fake.to("/oauth/register").size());
    }
}
