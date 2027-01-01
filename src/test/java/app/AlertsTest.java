package app;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.traderspost.TradersPostClient;
import io.traderspost.relay.Person;
import io.traderspost.stream.StreamSubscription;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

final class AlertsTest {
    private static final Person WHO = new Person() {
        @Override
        public String accountId() {
            return "one";
        }

        @Override
        public String name() {
            return "Test account";
        }

        @Override
        public TradersPostClient client() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void subscribe(StreamSubscription subscription) {
            throw new UnsupportedOperationException();
        }
    };

    private static String order(String id, String filled) {
        return "{\"id\": \"" + id + "\", \"symbol\": \"AAPL\", \"side\": \"buy\", \"filled_quantity\": \"" + filled
            + "\", \"average_fill_price\": \"200\"}";
    }

    private static String message(String type, String data) {
        return "{\"type\": \"" + type + "\", \"subscriptions\": [\"s\"], \"context\": {\"connection_account_id\": \"a\", \"mode\": \"paper\"}, "
            + "\"channel\": \"orders\", \"event\": \"updated\", \"seq\": 1, \"ts\": \"2026-01-01T00:00:00Z\", \"as_of\": \"2026-01-01T00:00:00Z\", "
            + "\"reason\": \"subscribed\", \"part\": 1, \"parts\": 1, \"data\": " + data + "}";
    }

    private static String snapshot(String... orders) {
        return message("snapshot", "{\"orders\": [" + String.join(", ", orders) + "]}");
    }

    private static String changed(String order, String fill) {
        return message("order", "{\"order\": " + order + ", \"fill\": " + fill + "}");
    }

    @Test
    void aFillIsToldOnceAlsoWhenItWasMissed() throws Exception {
        var told = new ArrayList<String>();
        var alerts = new Alerts((who, text) -> told.add(text));
        for (var message : Messages.read(
            snapshot(order("before", "5"), order("works", "0")),
            changed(order("works", "0"), "null"),
            changed(order("works", "3"), "{\"execution_id\": \"e\", \"quantity\": \"3\", \"price\": \"199\"}"),
            changed(order("works", "3"), "null"), // the same once more
            snapshot(order("before", "5"), order("works", "10")),
            snapshot(order("before", "5"), order("works", "10")))) {
            alerts.happened(WHO, message);
        }
        assertEquals(List.of("Filled: buy 3 AAPL at 199.", "Filled: buy 10 AAPL at 200."), told);
    }
}
