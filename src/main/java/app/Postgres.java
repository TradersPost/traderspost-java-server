package app;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.traderspost.relay.Store;
import java.net.URI;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Keeps the sign-ins in PostgreSQL: values and claims in one table. What it gets is encrypted already. The times are those of the database, which all
 * processes share. To keep them somewhere else, write the five functions of {@link Store} for it and give that to the relay in Main.java.
 */
final class Postgres implements Store, AutoCloseable {
    private final HikariDataSource pool;

    /** @param address such as {@code postgres://user:password@host:5432/database?sslmode=require} */
    Postgres(String address) throws SQLException {
        pool = new HikariDataSource(settings(address));
        try (var connection = pool.getConnection()) {
            makeTable(connection);
        } catch (SQLException failed) {
            pool.close();
            throw failed;
        }
    }

    private static HikariConfig settings(String address) {
        var at = URI.create(address);
        var settings = new HikariConfig();
        settings.setJdbcUrl("jdbc:postgresql://" + at.getHost() + (at.getPort() < 0 ? "" : ":" + at.getPort()) + at.getRawPath()
            + (at.getRawQuery() == null ? "" : "?" + at.getRawQuery()));
        if (at.getUserInfo() != null) {
            var user = at.getUserInfo().split(":", 2);
            settings.setUsername(user[0]);
            settings.setPassword(user.length == 2 ? user[1] : "");
        }
        settings.setConnectionTimeout(Duration.ofSeconds(5).toMillis());
        settings.addDataSourceProperty("socketTimeout", "20"); // seconds, for a connection that was lost without a word

        return settings;
    }

    private static void makeTable(Connection connection) throws SQLException {
        connection.setAutoCommit(false);
        try (var statement = connection.createStatement()) {
            // The lock is for processes that start at the same time.
            statement.execute("SELECT pg_advisory_xact_lock(hashtext('traderspost_server'))");
            statement.execute("""
                CREATE TABLE IF NOT EXISTS traderspost_server (key text PRIMARY KEY, value bytea, holder text, ends timestamptz NOT NULL);
                CREATE INDEX IF NOT EXISTS traderspost_server_ends ON traderspost_server (ends)""");
        }
        connection.commit();
    }

    @Override
    public void close() {
        pool.close();
    }

    @Override
    public Optional<byte[]> get(String key) throws SQLException {
        return query("SELECT value FROM traderspost_server WHERE key = ? AND ends > now()", row -> row.getBytes(1), key).stream().findFirst();
    }

    @Override
    public void put(String key, byte[] value, Instant ends) throws SQLException {
        update("DELETE FROM traderspost_server WHERE ends < now() - interval '1 minute'");
        update("""
            INSERT INTO traderspost_server (key, value, ends) VALUES (?, ?, ?)
            ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value, ends = EXCLUDED.ends""", key, value, ends.atOffset(ZoneOffset.UTC));
    }

    @Override
    public boolean delete(String key) throws SQLException {
        return query("DELETE FROM traderspost_server WHERE key = ? RETURNING ends > now()", row -> row.getBoolean(1), key).contains(true);
    }

    @Override
    public List<String> keys(String prefix) throws SQLException {
        return query("SELECT key FROM traderspost_server WHERE starts_with(key, ?) AND ends > now()", row -> row.getString(1), prefix);
    }

    /** It is one statement, so that two processes cannot both get the key. */
    @Override
    public boolean claim(String key, String holder, Duration lasts) throws SQLException {
        return update("""
            INSERT INTO traderspost_server AS held (key, holder, ends) VALUES ('claim ' || ?, ?, now() + ? * interval '1 millisecond')
            ON CONFLICT (key) DO UPDATE SET holder = EXCLUDED.holder, ends = EXCLUDED.ends
            WHERE held.holder = EXCLUDED.holder OR held.ends <= now()""", key, holder, lasts.toMillis()) == 1;
    }

    private interface Row<T> {
        T read(ResultSet row) throws SQLException;
    }

    private <T> List<T> query(String sql, Row<T> row, Object... values) throws SQLException {
        try (var connection = pool.getConnection();
            var statement = prepare(connection, sql, values);
            var rows = statement.executeQuery()) {
            var all = new ArrayList<T>();
            while (rows.next()) {
                all.add(row.read(rows));
            }

            return all;
        }
    }

    private int update(String sql, Object... values) throws SQLException {
        try (var connection = pool.getConnection();
            var statement = prepare(connection, sql, values)) {
            return statement.executeUpdate();
        }
    }

    private static PreparedStatement prepare(Connection connection, String sql, Object... values) throws SQLException {
        var statement = connection.prepareStatement(sql);
        for (var at = 0; at < values.length; at++) {
            statement.setObject(at + 1, values[at]);
        }

        return statement;
    }
}
