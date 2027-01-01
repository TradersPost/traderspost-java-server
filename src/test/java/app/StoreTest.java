package app;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.traderspost.relay.MemoryStore;
import io.traderspost.relay.Store;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

final class StoreTest {
    private static final Duration HOUR = Duration.ofHours(1);
    private static final List<Postgres> OPEN = new ArrayList<>();

    /** The one in memory and, with TEST_DATABASE_URL, the one in PostgreSQL. Add yours: all must do the same. */
    static Stream<Store> stores() throws Exception {
        var address = System.getenv("TEST_DATABASE_URL");
        if (address == null) {
            System.out.println("PostgreSQL is not tested: TEST_DATABASE_URL is not set.");

            return Stream.of(new MemoryStore());
        }
        // Processes that start at the same time.
        together(5, () -> {
            new Postgres(address).close();

            return true;
        });
        OPEN.add(new Postgres(address));

        return Stream.of(new MemoryStore(), OPEN.getLast());
    }

    @AfterAll
    static void close() {
        OPEN.forEach(Postgres::close);
    }

    /** How many of them said yes. */
    private static int together(int many, Callable<Boolean> call) throws Exception {
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var yes = 0;
            for (var one : threads.invokeAll(Collections.nCopies(many, call))) {
                yes += one.get() ? 1 : 0;
            }

            return yes;
        }
    }

    private static String value(Store store, String key) throws Exception {
        return store.get(key).map(value -> new String(value, StandardCharsets.UTF_8)).orElse("none");
    }

    private static void put(Store store, String key, String value, Duration lasts) throws Exception {
        store.put(key, value.getBytes(StandardCharsets.UTF_8), Instant.now().plus(lasts));
    }

    @ParameterizedTest
    @MethodSource("stores")
    void itKeepsWhatItShould(Store store) throws Exception {
        var key = "test/" + System.nanoTime() + "/";
        assertEquals("none", value(store, key + "a"));
        put(store, key + "a", "one", HOUR);
        put(store, key + "a", "two", HOUR);
        put(store, key + "old", "gone", Duration.ofSeconds(-1));
        assertEquals("two", value(store, key + "a"));
        assertEquals("none", value(store, key + "old"));
        assertEquals(false, store.delete(key + "old"));
        assertEquals(List.of(key + "a"), store.keys(key));
        // Of many at the same time one takes it, and one gets the claim.
        assertEquals(1, together(20, () -> store.delete(key + "a")));
        assertEquals(1, together(20, () -> store.claim(key + "a", "holder " + Thread.currentThread().threadId(), HOUR)));
        assertEquals("none", value(store, key + "a")); // a claim is not a value
        assertEquals(List.of(), store.keys(key));
    }

    @ParameterizedTest
    @MethodSource("stores")
    void aClaimCanBeLongerGivenBackAndRunOut(Store store) throws Exception {
        var key = "test/" + System.nanoTime();
        assertEquals(true, store.claim(key, "one", HOUR));
        assertEquals(false, store.claim(key, "two", HOUR));
        assertEquals(false, store.claim(key, "two", Duration.ZERO));
        assertEquals(true, store.claim(key, "one", HOUR));
        assertEquals(true, store.claim(key, "one", Duration.ZERO));
        assertEquals(true, store.claim(key, "two", Duration.ofMillis(300)));
        assertEquals(false, store.claim(key, "one", HOUR));
        Thread.sleep(400);
        assertEquals(true, store.claim(key, "one", HOUR));
    }
}
