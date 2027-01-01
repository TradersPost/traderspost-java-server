package app;

import io.traderspost.model.Order;
import io.traderspost.relay.Person;
import io.traderspost.stream.StreamContext;
import io.traderspost.stream.StreamEvent;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import org.slf4j.LoggerFactory;

/** An example of your own code: it tells of every fill. With ALWAYS_ON it does so when no app is open too. Change {@link #print} to send it where you want. */
final class Alerts {
    private final BiConsumer<Person, String> notify;
    /** How much of each order was filled when it was last heard of. */
    private final Map<String, String> filled = new ConcurrentHashMap<>();
    /** The accounts whose orders were heard of before. */
    private final Set<String> known = ConcurrentHashMap.newKeySet();

    Alerts(BiConsumer<Person, String> notify) {
        this.notify = notify;
    }

    /** Where an alert goes. Here it is only printed. A mail, a text message or a chat goes in its place. */
    static void print(Person who, String text) {
        LoggerFactory.getLogger(Alerts.class).info(text);
    }

    void happened(Person who, StreamEvent event) {
        switch (event) {
            case StreamEvent.OrderUpdate change -> {
                var order = change.getOrder();
                if (isNews(who, change.getContext(), order)) {
                    var fill = change.getFill();
                    notify.accept(who, fill == null ? describe(order) : describe(order, fill.getQuantity(), fill.getPrice()));
                }
            }
            case StreamEvent.Snapshot snapshot when String.valueOf(snapshot.getChannel()).equals("orders") -> {
                // The first one says what was there before. A later one comes after an interruption, and tells what was missed.
                var account = account(who, snapshot.getContext());
                var missed = known.contains(account);
                if (snapshot.getPart() == snapshot.getParts()) {
                    known.add(account);
                }
                for (var order : snapshot.getOrders()) {
                    if (isNews(who, snapshot.getContext(), order) && missed) {
                        notify.accept(who, describe(order));
                    }
                }
            }
            default -> {
                // Prices and positions are not for alerts.
            }
        }
    }

    /** Whether more of the order is filled than was known. */
    private boolean isNews(Person who, StreamContext context, Order order) {
        if (order.getId() == null) {
            return false;
        }
        var now = Objects.requireNonNullElse(order.getFilledQuantity(), "");
        var before = filled.put(account(who, context) + " " + order.getId(), now);

        return !now.equals(before) && !now.matches("[0.]*");
    }

    private static String account(Person who, StreamContext context) {
        return who.accountId() + " " + context.getConnectionAccountId() + " " + context.getMode();
    }

    private static String describe(Order order) {
        return describe(order, order.getFilledQuantity(), order.getAverageFillPrice());
    }

    private static String describe(Order order, String quantity, String price) {
        return "Filled: " + order.getSide() + " " + quantity + " " + order.getSymbol() + (price == null ? "." : " at " + price + ".");
    }
}
