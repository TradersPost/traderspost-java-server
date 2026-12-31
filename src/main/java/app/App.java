package app;

import app.Gate.Answer;
import app.Gate.Refused;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.traderspost.TradersPostApiException;
import io.traderspost.TradersPostException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

final class App {
    // Where a sign-in may go back to: the client of this app, in a browser on this computer and on a phone. The last is the `scheme` in its app.json.
    private static final String CLIENT_ADDRESSES = "http://localhost/ http://127.0.0.1/ com.example.traderspostjavaserver://signed-in";

    final Gate gate;

    App(String api, String address, List<String> clientAddresses) {
        gate = new Gate(api, address, "traderspost-java-server", clientAddresses);
    }

    static App fromEnvironment(List<String> args) {
        // With --demo it talks to the pretend TradersPost server that `npm run demo` of the client starts.
        var api = args.contains("--demo") ? "http://127.0.0.1:8898" : "https://api.traderspost.io";

        return new App(
            setting("TRADERSPOST_BASE_URL", api),
            setting("ADDRESS", "http://127.0.0.1:" + port()),
            List.of(setting("CLIENT_ADDRESSES", CLIENT_ADDRESSES).trim().split("\\s+")));
    }

    static int port() {
        return Integer.parseInt(setting("PORT", "8000"));
    }

    static String setting(String name, String otherwise) {
        var value = System.getenv(name);

        return value == null || value.isEmpty() ? otherwise : value;
    }

    /** A call of your own, made with the SDK for the person who is signed in. Your server starts here. */
    private Answer hello(HttpExchange exchange) throws IOException {
        Gate.only("GET", exchange);
        try (var traderspost = gate.traderspost(exchange)) {
            return Answer.json(200, Map.of("hello", traderspost.account().get().getName()));
        }
    }

    private Answer route(HttpExchange exchange) throws IOException {
        return switch (Gate.path(exchange)) {
            case "/hello" -> hello(exchange);
            default -> gate.answer(exchange);
        };
    }

    HttpServer start(InetSocketAddress at) throws IOException {
        System.setProperty("sun.net.httpserver.nodelay", "true"); // without it each answer can wait 40 ms
        var server = HttpServer.create(at, 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::handle);
        server.start();

        return server;
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            var answer = exchange.getRequestMethod().equals("OPTIONS") ? Answer.empty(204) : answer(exchange);
            var headers = exchange.getResponseHeaders();
            answer.headers().forEach(headers::set);
            // Any page may ask, as only the client has a token. There are no cookies.
            headers.set("Access-Control-Allow-Origin", "*");
            headers.set("Access-Control-Expose-Headers", "*");
            headers.set("Access-Control-Allow-Methods", "GET, POST, PUT, PATCH, DELETE");
            var asked = exchange.getRequestHeaders().getFirst("Access-Control-Request-Headers");
            if (asked != null) {
                headers.set("Access-Control-Allow-Headers", asked);
            }
            var hasBody = answer.body().length > 0 && !exchange.getRequestMethod().equals("HEAD");
            exchange.sendResponseHeaders(answer.status(), hasBody ? answer.body().length : -1);
            if (hasBody) {
                exchange.getResponseBody().write(answer.body());
            }
        }
    }

    private Answer answer(HttpExchange exchange) throws IOException {
        try {
            return route(exchange);
        } catch (Refused refused) {
            return refused.answer();
        } catch (TradersPostException error) {
            return failed(error);
        } catch (RuntimeException error) {
            // Without its message, which can have an address or a token in it.
            System.err.println("A call failed: " + error.getClass().getName() + " at " + error.getStackTrace()[0]);

            return new Refused(500, "server_error", "This server made a mistake.").answer();
        }
    }

    /** TradersPost refused a call of your own, or did not answer. */
    private static Answer failed(TradersPostException error) {
        var status = error instanceof TradersPostApiException && error.getStatus() >= 400 ? error.getStatus() : 502;

        return new Refused(status, "traderspost_failed", "TradersPost did not do this.").answer();
    }
}
