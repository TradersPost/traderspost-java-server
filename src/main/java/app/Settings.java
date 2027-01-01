package app;

import java.util.List;
import java.util.Map;

/**
 * What the environment says.
 *
 * @param database empty when there is none. Then sign-ins are in memory, and gone when the server stops.
 */
record Settings(String host, int port, String api, String address, List<String> clients, String database, String secret, boolean alwaysOn) {
    // Where a sign-in may go back to: the client of this app, in a browser on this computer and on a phone. The last is the `scheme` in its app.json.
    private static final String CLIENT_ADDRESSES = "http://localhost/ http://127.0.0.1/ com.example.traderspostjavaserver://signed-in";

    static Settings from(Map<String, String> environment, boolean demo) {
        var port = setting(environment, "PORT", "8000");

        return new Settings(
            setting(environment, "HOST", "127.0.0.1"),
            Integer.parseInt(port),
            // With --demo it is the pretend TradersPost server that `npm run demo` of the client starts.
            setting(environment, "TRADERSPOST_BASE_URL", demo ? "http://127.0.0.1:8898" : "https://api.traderspost.io"),
            setting(environment, "ADDRESS", "http://127.0.0.1:" + port),
            List.of(setting(environment, "CLIENT_ADDRESSES", CLIENT_ADDRESSES).trim().split("\\s+")),
            setting(environment, "DATABASE_URL", ""),
            setting(environment, "SECRET", ""),
            setting(environment, "ALWAYS_ON", "").equals("true"));
    }

    String[] clientAddresses() {
        return clients.toArray(String[]::new);
    }

    private static String setting(Map<String, String> environment, String name, String otherwise) {
        var value = environment.getOrDefault(name, "");

        return value.isEmpty() ? otherwise : value;
    }
}
