package app;

import com.zaxxer.hikari.pool.HikariPool.PoolInitializationException;
import java.sql.SQLException;
import java.util.Arrays;

/** Starts the server. It goes on until it is told to stop. */
public final class Main {
    private Main() {}

    /** With {@code --demo} it talks to the pretend TradersPost server that {@code npm run demo} of the client starts. */
    public static void main(String[] args) {
        try {
            serve(Settings.from(System.getenv(), Arrays.asList(args).contains("--demo")));
        } catch (SQLException | PoolInitializationException failed) {
            stop("The database does not work: " + failed.getMessage());
        } catch (IllegalArgumentException | IllegalStateException failed) {
            stop(failed.getMessage());
        }
    }

    private static void serve(Settings settings) throws SQLException {
        var store = settings.database().isEmpty() ? null : new Postgres(settings.database());
        var relay = new App().relay(settings, store);
        relay.listen(settings.host(), settings.port());
        System.out.println("The server listens on http://" + settings.host() + ":" + settings.port());
        // The calls that are under way get their answer, and your own code stops, so that another process can go on with it at once.
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            relay.close();
            if (store != null) {
                store.close();
            }
        }));
    }

    private static void stop(String why) {
        System.err.println("The server does not start. " + why);
        System.exit(1);
    }
}
