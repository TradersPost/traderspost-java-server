package app;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

final class AppTest {
    /** What the client may call, and what is next to it. */
    @ParameterizedTest
    @CsvSource({
        "GET, /v1/connection-accounts/a/positions/BTC%2FUSD, true",
        "POST, /v1/streaming/sessions, true",
        "POST, /v1/connection-accounts/a/orders, false",
        "DELETE, /v1/strategies/a, false",
        "GET, /v1/../oauth/token, false",
    })
    void theClientMayReadAndNotTrade(String method, String path, boolean may) {
        assertEquals(may, Arrays.stream(App.ALLOWED).anyMatch(one -> one.matches(method, path)));
    }

    @Test
    void theEnvironmentDecides() {
        var usual = Settings.from(Map.of("PORT", ""), true);
        assertEquals("http://127.0.0.1:8000 http://127.0.0.1:8898", usual.address() + " " + usual.api());
        var other = Settings.from(Map.of("CLIENT_ADDRESSES", " https://a.test/  b://c ", "ALWAYS_ON", "true", "PORT", "9"), false);
        assertEquals(List.of("https://a.test/", "b://c"), other.clients());
        assertEquals("http://127.0.0.1:9 true", other.address() + " " + other.alwaysOn());
    }

    @Test
    void itListensAndStops() {
        try (var relay = new App().relay(Settings.from(Map.of(), true), null)) {
            relay.listen("127.0.0.1", 0);
        }
    }
}
