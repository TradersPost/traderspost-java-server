package app;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import io.traderspost.OAuth;
import io.traderspost.Scope;
import io.traderspost.TokenSet;
import io.traderspost.TradersPostClient;
import io.traderspost.TradersPostException;
import io.traderspost.TradersPostOAuthException;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Stands between the client of this app and TradersPost.
 *
 * <p>To the client it looks like TradersPost: the same sign-in and the same calls, so the client only needs this address in place of the real one.
 * But the tokens of TradersPost stay here. The client gets a token of this server, which opens nothing else. It is sent in a header and never in a
 * cookie, so no other page can use it and there is nothing to forge.
 *
 * <p>Everything is kept in memory: after a restart people sign in again. To keep it, use a store that encrypts it, and one lock for all processes.
 */
final class Gate {
    /** A call that the client may make. The whole path has to match. */
    record Allowed(String method, Pattern path) {
        Allowed(String method, String path) {
            this(method, Pattern.compile(path));
        }
    }

    // What the client may call: it can read everything, and open the live stream. Anything else is refused, orders too. Add what your app needs, one
    // line each, such as new Allowed("POST", "/v1/connection-accounts/[^/]+/orders").
    private static final List<Allowed> ALLOWED = List.of(
        new Allowed("GET", "/v1(/[A-Za-z0-9%][A-Za-z0-9._~:=!%-]*)+"),
        new Allowed("POST", "/v1/streaming/sessions"));

    // What the client may ask for. Trading with real money is not in it.
    private static final List<Scope> SCOPES =
        List.of(Scope.READ_ACCOUNT, Scope.READ_TRADING, Scope.WRITE_TRADING_PAPER, Scope.STREAM_MARKET, Scope.STREAM_TRADING);

    private static final List<String> SENT_ON = List.of("Accept", "Content-Type", "Idempotency-Key");
    private static final List<String> SENT_BACK = List.of("Content-Type", "Retry-After", "X-Request-Id");
    private static final Duration SIGN_IN = Duration.ofMinutes(10);
    private static final Duration SESSION = Duration.ofDays(30);
    // TradersPost deletes an app that nobody signed in to for 30 days.
    private static final Duration REGISTERED = Duration.ofDays(29);
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final Pattern HERE = Pattern.compile("(http://(?:localhost|127\\.0\\.0\\.1))(?::[0-9]+)?/?");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ObjectMapper JSON = new ObjectMapper();

    /** What this server answers. */
    record Answer(int status, byte[] body, Map<String, String> headers) {
        static Answer empty(int status) {
            return new Answer(status, new byte[0], Map.of());
        }

        static Answer json(int status, Map<String, ?> body) {
            return json(status, body, "application/json");
        }

        static Answer json(int status, Map<String, ?> body, String type) {
            try {
                return new Answer(status, JSON.writeValueAsBytes(body), Map.of("Content-Type", type));
            } catch (JsonProcessingException error) {
                throw new IllegalArgumentException(error);
            }
        }

        static Answer redirect(String address) {
            return new Answer(302, new byte[0], Map.of("Location", address));
        }
    }

    /** An answer that says no, as TradersPost writes it. */
    static final class Refused extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final int status;
        private final String code;

        Refused(int status, String code, String detail) {
            super(detail);
            this.status = status;
            this.code = code;
        }

        Answer answer() {
            var body = Map.of("type", "about:blank", "title", getMessage(), "status", status, "code", code, "detail", getMessage());

            return Answer.json(status, body, "application/problem+json");
        }
    }

    /** This server, as an app that TradersPost knows. Tokens are only renewed by the app they were given to. */
    private static final class Registered {
        final OAuth oauth;
        final String issuer;
        volatile Instant ends;

        Registered(OAuth oauth, String issuer, Instant ends) {
            this.oauth = oauth;
            this.issuer = issuer;
            this.ends = ends;
        }
    }

    /** What is kept while the person is at TradersPost: what the client asked, and what this server asked for it. */
    private record SignIn(
        String clientAddress, String clientState, String clientChallenge, Registered traderspost, String state, String codeVerifier, Instant ends) {}

    /** What a code of this server stands for, until the client takes it. */
    private record Code(SignIn signIn, TokenSet tokens) {}

    /** Somebody who is signed in. */
    private static final class Session {
        final OAuth oauth;
        final Instant ends = Instant.now().plus(SESSION);
        final ReentrantLock lock = new ReentrantLock();
        volatile TokenSet tokens;
        String refreshToken;

        Session(OAuth oauth, TokenSet tokens) {
            this.oauth = oauth;
            take(tokens);
        }

        void take(TokenSet tokens) {
            this.tokens = tokens;
            this.refreshToken = tokens.getRefreshToken();
        }
    }

    private final String api;
    private final String address;
    private final String name;
    private final List<String> clientAddresses;
    private final HttpClient http = once();
    private final Map<String, SignIn> signIns = new ConcurrentHashMap<>();
    private final Map<String, Code> codes = new ConcurrentHashMap<>();
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final ReentrantLock registering = new ReentrantLock();
    private Registered registered;

    // Only the tests change these.
    List<Allowed> allowed = ALLOWED;
    Duration registeredFor = REGISTERED;

    /** {@code address} is that of this server, and {@code clientAddresses} are the only ones a sign-in goes back to: a scheme of the app or a page. */
    Gate(String api, String address, String name, List<String> clientAddresses) {
        this.api = api;
        this.address = address;
        this.name = name;
        this.clientAddresses = clientAddresses.stream().map(Gate::withoutPort).toList();
    }

    /** An HTTP client that sends a call once. By itself Java repeats a GET whose connection breaks, and this limit is the only way to stop it. */
    private static HttpClient once() {
        System.setProperty("jdk.httpclient.redirects.retrylimit", "1");

        return HttpClient.newBuilder().connectTimeout(TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    // --- For your own calls -------------------------------------------------------------------------------------------------------------

    /** The SDK for the person who sent the request. Throws a 401 when nobody is signed in, or when the sign-in has ended. */
    TradersPostClient traderspost(HttpExchange exchange) {
        var session = session(exchange);
        accessToken(session);

        return TradersPostClient.builder().tokenProvider(() -> accessToken(session)).baseUrl(api).httpClient(http).build();
    }

    /** The path as it was sent. It is empty for an address with a host in it, which is not one of this server. */
    static String path(HttpExchange exchange) {
        var asked = exchange.getRequestURI();

        return asked.getRawAuthority() == null ? asked.getRawPath() : "";
    }

    static void only(String method, HttpExchange exchange) {
        if (!exchange.getRequestMethod().equals(method)) {
            throw new Refused(405, "method_not_allowed", "This address takes a " + method + ".");
        }
    }

    // --- The sign-in, as the client sees it ---------------------------------------------------------------------------------------------

    Answer answer(HttpExchange exchange) throws IOException {
        var path = path(exchange);
        if (path.startsWith("/v1/")) {
            return passOn(exchange, path);
        }
        var method = switch (path) {
            case "/.well-known/oauth-authorization-server", "/oauth/authorize", "/oauth/back" -> "GET";
            case "/oauth/register", "/oauth/token", "/oauth/revoke" -> "POST";
            default -> throw new Refused(404, "not_found", "There is nothing here.");
        };
        only(method, exchange);

        return switch (path) {
            case "/oauth/register" -> register();
            case "/oauth/authorize" -> authorize(values(exchange.getRequestURI().getRawQuery()));
            case "/oauth/back" -> back(exchange.getRequestURI());
            case "/oauth/token" -> token(form(exchange));
            case "/oauth/revoke" -> revoke(form(exchange));
            default -> about();
        };
    }

    private Answer about() {
        var at = address + "/oauth";

        return Answer.json(200, Map.of(
            "issuer", address,
            "authorization_endpoint", at + "/authorize",
            "token_endpoint", at + "/token",
            "registration_endpoint", at + "/register",
            "revocation_endpoint", at + "/revoke",
            "response_types_supported", List.of("code"),
            "grant_types_supported", List.of("authorization_code"),
            "code_challenge_methods_supported", List.of("S256"),
            "token_endpoint_auth_methods_supported", List.of("none"),
            "authorization_response_iss_parameter_supported", true));
    }

    /** There is one client, this app's own. */
    private static Answer register() {
        return Answer.json(201, Map.of("client_id", "client", "token_endpoint_auth_method", "none"));
    }

    /** Sends the person on to TradersPost. The client proves with its challenge that it is the one that asked. */
    private Answer authorize(Map<String, String> asked) {
        var clientAddress = asked.getOrDefault("redirect_uri", "");
        if (!clientAddresses.contains(withoutPort(clientAddress))) {
            throw new Refused(400, "invalid_request", "This address is not one of the client of this app.");
        }
        var challenge = asked.getOrDefault("code_challenge", "");
        if (!"S256".equals(asked.get("code_challenge_method")) || challenge.isEmpty()) {
            throw new Refused(400, "invalid_request", "A sign-in needs a code challenge.");
        }
        var traderspost = registered();
        var wanted = Arrays.asList(asked.getOrDefault("scope", "").split("\\s+"));
        var scopes = SCOPES.stream().filter(scope -> wanted.contains(scope.getValue())).toList();
        var ours = traderspost.oauth.newAuthorizationRequest(address + "/oauth/back", scopes.isEmpty() ? List.of(Scope.READ_ACCOUNT) : scopes);
        forgetOld();
        signIns.put(ours.getState(), new SignIn(
            clientAddress, asked.getOrDefault("state", ""), challenge, traderspost, ours.getState(), ours.getCodeVerifier(), Instant.now().plus(SIGN_IN)));

        return Answer.redirect(ours.getUrl());
    }

    /** TradersPost sends the person here. The tokens stay, and the client gets a code of this server. */
    private Answer back(URI asked) {
        forgetOld();
        var signIn = signIns.remove(values(asked.getRawQuery()).getOrDefault("state", ""));
        if (signIn == null) {
            throw new Refused(400, "invalid_request", "This sign-in is over. Start it again.");
        }
        var traderspost = signIn.traderspost;
        var answer = new LinkedHashMap<String, String>();
        answer.put("state", signIn.clientState);
        answer.put("iss", address);
        try {
            var code = OAuth.parseCallback(address + asked, signIn.state, traderspost.issuer);
            var tokens = traderspost.oauth.exchange(code, address + "/oauth/back", signIn.codeVerifier);
            traderspost.ends = Instant.now().plus(registeredFor);
            var ours = secret();
            codes.put(hash(ours), new Code(signIn, tokens));
            answer.put("code", ours);
        } catch (TradersPostException error) {
            answer.put("error", "access_denied".equals(error.getCode()) ? "access_denied" : "server_error");
        }
        var query = answer.entrySet().stream()
            .map(one -> one.getKey() + "=" + URLEncoder.encode(one.getValue(), StandardCharsets.UTF_8))
            .collect(Collectors.joining("&"));

        return Answer.redirect(signIn.clientAddress + (signIn.clientAddress.contains("?") ? "&" : "?") + query);
    }

    /** Takes the code, once, for a token of this server. */
    private Answer token(Map<String, String> sent) {
        forgetOld();
        var code = codes.remove(hash(sent.getOrDefault("code", "")));
        if (code == null
            || !code.signIn.clientAddress.equals(sent.get("redirect_uri"))
            || !same(OAuth.codeChallenge(sent.getOrDefault("code_verifier", "")), code.signIn.clientChallenge)) {
            return Answer.json(400, Map.of("error", "invalid_grant"));
        }
        var token = secret();
        sessions.put(hash(token), new Session(code.signIn.traderspost.oauth, code.tokens));
        var answer = Answer.json(200, Map.of(
            "access_token", token,
            "token_type", "Bearer",
            "expires_in", SESSION.toSeconds(),
            "scope", String.join(" ", code.tokens.getScopes())));

        return new Answer(200, answer.body, Map.of("Content-Type", "application/json", "Cache-Control", "no-store"));
    }

    /** Signs out: here, and at TradersPost. */
    private Answer revoke(Map<String, String> sent) {
        var session = sessions.remove(hash(sent.getOrDefault("token", "")));
        if (session != null) {
            session.lock.lock();
            try {
                session.oauth.revoke(session.refreshToken != null ? session.refreshToken : session.tokens.getAccessToken());
            } finally {
                session.lock.unlock();
            }
        }

        return Answer.empty(200);
    }

    // --- The calls ----------------------------------------------------------------------------------------------------------------------

    /** Sends an allowed call to TradersPost, once. It is never repeated: an order without an answer may have reached the broker. */
    private Answer passOn(HttpExchange exchange, String path) throws IOException {
        var session = session(exchange);
        var method = exchange.getRequestMethod();
        if (path.toLowerCase().contains("%2e")
            || allowed.stream().noneMatch(one -> one.method.equals(method) && one.path.matcher(path).matches())) {
            throw new Refused(403, "not_allowed_here", "The server of this app does not pass on this call.");
        }
        var query = exchange.getRequestURI().getRawQuery();
        var body = exchange.getRequestBody().readAllBytes();
        var request = HttpRequest.newBuilder(URI.create(api + path + (query == null ? "" : "?" + query)))
            .method(method, body.length == 0 ? BodyPublishers.noBody() : BodyPublishers.ofByteArray(body));
        for (var header : SENT_ON) {
            var value = exchange.getRequestHeaders().getFirst(header);
            if (value != null) {
                request.header(header, value);
            }
        }
        HttpResponse<byte[]> answer;
        try {
            answer = send(request.header("Authorization", "Bearer " + accessToken(session)).build());
        } catch (IOException | TradersPostException error) {
            throw new Refused(504, "no_answer", "TradersPost did not answer. The call may have arrived: look before you repeat it.");
        }
        var headers = new HashMap<String, String>();
        SENT_BACK.forEach(header -> answer.headers().firstValue(header).ifPresent(value -> headers.put(header, value)));

        return new Answer(answer.statusCode(), answer.body(), headers);
    }

    /** The timeout is for the whole answer. The one of a request ends when the headers are there. */
    private HttpResponse<byte[]> send(HttpRequest request) throws IOException {
        var sending = http.sendAsync(request, BodyHandlers.ofByteArray());
        try {
            return sending.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException | InterruptedException error) {
            sending.cancel(true);
            throw new IOException(error);
        }
    }

    private Session session(HttpExchange exchange) {
        var header = exchange.getRequestHeaders().getFirst("Authorization");
        var parts = (header == null ? "" : header).split(" ", 2);
        var session = parts.length == 2 && parts[0].equalsIgnoreCase("Bearer") ? sessions.get(hash(parts[1])) : null;
        if (session == null || session.ends.isBefore(Instant.now())) {
            throw new Refused(401, "unauthorized", "Sign in first.");
        }

        return session;
    }

    /** The token for TradersPost, renewed when it is about to end. The renewal goes on when the caller gives up: nothing interrupts its thread. */
    private static String accessToken(Session session) {
        if (aboutToEnd(session)) {
            session.lock.lock();
            try {
                if (aboutToEnd(session)) {
                    renew(session);
                }
            } finally {
                session.lock.unlock();
            }
        }

        return session.tokens.getAccessToken();
    }

    private static boolean aboutToEnd(Session session) {
        return session.tokens.expired(Duration.ofMinutes(1));
    }

    private static void renew(Session session) {
        var refreshToken = session.refreshToken;
        if (refreshToken == null) {
            throw new Refused(401, "unauthorized", "The sign-in has ended. Sign in again.");
        }
        // Gone before it is sent: sending one twice ends the whole sign-in.
        session.refreshToken = null;
        try {
            session.take(session.oauth.refresh(refreshToken));
        } catch (TradersPostOAuthException error) {
            if (!error.isRetryable()) {
                throw new Refused(401, "unauthorized", "The sign-in has ended. Sign in again.");
            }
            session.refreshToken = refreshToken; // it was refused before it was spent
            throw error;
        }
    }

    /** Makes this server known to TradersPost, at the first sign-in. */
    private Registered registered() {
        registering.lock();
        try {
            if (registered == null || registered.ends.isBefore(Instant.now())) {
                var oauth = OAuth.builder().baseUrl(api).httpClient(http);
                var metadata = oauth.build().discover();
                var app = oauth.build().register(name, List.of(address + "/oauth/back"));
                oauth.clientId(app.getClientId()).withMetadata(metadata);
                registered = new Registered(oauth.build(), metadata.getIssuer(), Instant.now().plus(registeredFor));
            }

            return registered;
        } finally {
            registering.unlock();
        }
    }

    private void forgetOld() {
        var now = Instant.now();
        signIns.values().removeIf(one -> one.ends.isBefore(now));
        codes.values().removeIf(one -> one.signIn.ends.isBefore(now));
        sessions.values().removeIf(one -> one.ends.isBefore(now));
    }

    private static String secret() {
        var bytes = new byte[32];
        RANDOM.nextBytes(bytes);

        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String hash(String secret) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    private static boolean same(String one, String other) {
        return MessageDigest.isEqual(one.getBytes(StandardCharsets.UTF_8), other.getBytes(StandardCharsets.UTF_8));
    }

    /** On this computer the port can change, so it does not count there. */
    private static String withoutPort(String address) {
        var here = HERE.matcher(address);

        return here.matches() ? here.group(1) + "/" : address;
    }

    private static Map<String, String> form(HttpExchange exchange) throws IOException {
        return values(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
    }

    /** The first value of each name in a query or a form. */
    private static Map<String, String> values(String encoded) {
        var values = new HashMap<String, String>();
        try {
            for (var one : (encoded == null ? "" : encoded).split("&")) {
                var parts = one.split("=", 2);
                var value = parts.length == 2 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "";
                values.putIfAbsent(URLDecoder.decode(parts[0], StandardCharsets.UTF_8), value);
            }
        } catch (IllegalArgumentException error) {
            throw new Refused(400, "invalid_request", "This cannot be read.");
        }

        return values;
    }
}
