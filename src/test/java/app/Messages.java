package app;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.traderspost.model.StreamingSession;
import io.traderspost.stream.StreamBuilder;
import io.traderspost.stream.StreamEvent;
import io.traderspost.stream.StreamSubscription;
import io.traderspost.stream.WebSocketConnector;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;

/** Messages of TradersPost for a test of your own code, from their JSON. The SDK reads them as if they came over its connection. */
final class Messages {
    private Messages() {}

    static List<StreamEvent> read(String... texts) throws Exception {
        var session = new ObjectMapper().findAndRegisterModules().readValue("""
            {"subprotocol": "traderspost.v1", "accounts": [],
             "endpoints": {"trading": {"url": "wss://pretend.test/", "ticket": "t", "expires_at": "2099-01-01T00:00:00Z"}},
             "limits": {"max_connections": 2, "max_subscriptions": 25, "max_symbols": 100, "max_message_bytes": 16384}}""", StreamingSession.class);
        var all = new ArrayList<StreamEvent>();
        try (var stream = new StreamBuilder(() -> session, null)
            .connector(new Pretend(List.of(texts)))
            .subscribe(StreamSubscription.ordersAndPositions())
            .open()) {
            while (all.size() < texts.length) {
                var event = stream.next();
                if (event == null) {
                    throw new IllegalStateException("The stream ended.");
                }
                if (!(event instanceof StreamEvent.Hello)) {
                    all.add(event);
                }
            }
        }

        return all;
    }

    private static final class Pretend implements WebSocketConnector, WebSocketConnector.Connection {
        private final List<String> texts;
        /** How many messages the SDK wants. */
        private final Semaphore wanted = new Semaphore(0);

        Pretend(List<String> texts) {
            this.texts = texts;
        }

        @Override
        public Connection connect(URI url, String subprotocol, String ticket, Handler to, Duration timeout) {
            Thread.ofVirtual().start(() -> {
                to.onText("{\"type\": \"hello\", \"session_id\": \"s\", \"expires_at\": \"2099-01-01T00:00:00Z\"}");
                for (var text : texts) {
                    wanted.acquireUninterruptibly();
                    to.onText(text);
                }
            });

            return this;
        }

        @Override
        public void request() {
            wanted.release();
        }

        @Override
        public String getSubprotocol() {
            return "traderspost.v1";
        }

        @Override
        public CompletableFuture<Void> sendText(String text) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void sendClose(int code, String reason) {}

        @Override
        public void abort() {}
    }
}
