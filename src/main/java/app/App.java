package app;

import io.traderspost.Scope;
import io.traderspost.relay.Allow;
import io.traderspost.relay.Answer;
import io.traderspost.relay.Change;
import io.traderspost.relay.Person;
import io.traderspost.relay.Relay;
import io.traderspost.relay.Request;
import io.traderspost.relay.Store;
import io.traderspost.stream.StreamEvent;
import io.traderspost.stream.StreamSubscription;
import java.util.Map;

/** Your own code. Your server starts here. It may wait, such as for a database: each of these runs in a virtual thread of its own. */
final class App {
    // What the client may call: it can read everything, and open the live data. Anything else is refused, orders too. Add what your app needs, one line
    // each, such as new Allow("POST", "/v1/connection-accounts/[^/]+/orders"). The whole path has to match.
    static final Allow[] ALLOWED = {
        new Allow("GET", "/v1(/[A-Za-z0-9%][A-Za-z0-9._~:=!%-]*)+"),
        new Allow("POST", "/v1/streaming/sessions"),
    };

    // What the client may ask for. Trading with real money is not in it.
    private static final Scope[] SCOPES = {
        Scope.READ_ACCOUNT, Scope.READ_TRADING, Scope.WRITE_TRADING_PAPER, Scope.STREAM_MARKET, Scope.STREAM_TRADING,
    };

    private final Alerts alerts = new Alerts(Alerts::print);

    /**
     * Called when your code begins for a person: when their app opens live data, or with ALWAYS_ON as soon as they signed in and after each restart. What
     * it subscribes to goes on until they close the app, or with ALWAYS_ON for as long as they are signed in.
     */
    private void start(Person who) {
        who.subscribe(StreamSubscription.ordersAndPositions());
        // Prices for a strategy of your own come the same way, from the data of TradersPost or of a broker account:
        //
        //     who.subscribe(StreamSubscription.bars(BarTimeframe._1M, "AAPL").sources("traderspost"));
    }

    /**
     * Gets all of it, in order: orders, positions and prices. {@code who.client()} is the SDK for the person. The thread is interrupted when your code must
     * stop for them, as another process may go on with it.
     */
    private void happened(Person who, StreamEvent event) {
        alerts.happened(who, event);
    }

    /** Called before the client changes something, such as an order. Throw a {@code Refused} to refuse it, or change its body. */
    private void before(Change change) {}

    /** A call of your own. */
    private Answer hello(Request request, Person who) {
        return Answer.json(Map.of("hello", who.name()));
    }

    Relay relay(Settings settings, Store store) {
        var with = Relay.builder()
            .name("traderspost-java-server")
            .api(settings.api())
            .address(settings.address())
            .clientAddresses(settings.clientAddresses())
            .allow(ALLOWED)
            .scopes(SCOPES)
            .alwaysOn(settings.alwaysOn())
            .start(this::start)
            .happened(this::happened)
            .before(this::before);
        if (store != null) {
            with.store(store, settings.secret());
        }
        var relay = with.build();
        relay.handle("GET /hello", this::hello);

        return relay;
    }
}
