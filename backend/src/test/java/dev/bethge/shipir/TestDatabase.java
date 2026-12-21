package dev.bethge.shipir;

import org.testcontainers.postgresql.PostgreSQLContainer;

import java.net.URI;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

/**
 * A throwaway PostgreSQL database for tests. By default it is a Testcontainers {@code postgres:16-alpine}
 * container (needs Docker). Where the environment variable {@value #SANDBOX_URL_ENV} is set (the Taskpod sandbox
 * has no Docker but a PostgreSQL server) it instead creates a uniquely named empty database on that server and
 * drops it again on {@link #stop()}, so every test context or class still gets a database of its own.
 */
public final class TestDatabase {

    static final String SANDBOX_URL_ENV = "TASKPOD_POSTGRES_JDBC_URL";

    private final String adminUrl = sandboxUrl();
    private final PostgreSQLContainer container;
    private String database;

    private TestDatabase() {
        container = adminUrl == null ? new PostgreSQLContainer("postgres:16-alpine") : null;
    }

    public static TestDatabase create() {
        return new TestDatabase();
    }

    /** True when tests use the sandbox PostgreSQL server instead of a Testcontainers container. */
    public static boolean usesSandboxServer() {
        return sandboxUrl() != null;
    }

    private static String sandboxUrl() {
        String url = System.getenv(SANDBOX_URL_ENV);
        return url == null || url.isBlank() ? null : url;
    }

    public TestDatabase start() {
        if (container != null) {
            container.start();
            return this;
        }
        database = "shipir_test_" + UUID.randomUUID().toString().replace("-", "");
        execute("CREATE DATABASE " + database);
        return this;
    }

    public void stop() {
        if (container != null) {
            container.stop();
        } else if (database != null) {
            execute("DROP DATABASE IF EXISTS " + database + " WITH (FORCE)");
            database = null;
        }
    }

    public String getJdbcUrl() {
        if (container != null) {
            return container.getJdbcUrl();
        }
        // jdbc:postgresql://host:port/<db>?user=...  ->  same server and parameters, our database
        URI uri = URI.create(adminUrl.substring("jdbc:".length()));
        return "jdbc:" + uri.getScheme() + "://" + uri.getRawAuthority() + "/" + database
                + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
    }

    /** For the sandbox: the {@code user} parameter of the sandbox URL. */
    public String getUsername() {
        return container != null ? container.getUsername() : queryParameter("user");
    }

    /** For the sandbox: the {@code password} parameter of the sandbox URL, empty if there is none. */
    public String getPassword() {
        return container != null ? container.getPassword() : queryParameter("password");
    }

    private String queryParameter(String name) {
        String query = URI.create(adminUrl.substring("jdbc:".length())).getQuery();
        if (query != null) {
            for (String pair : query.split("&")) {
                if (pair.startsWith(name + "=")) {
                    return pair.substring(name.length() + 1);
                }
            }
        }
        return "";
    }

    private void execute(String sql) {
        try (Connection connection = DriverManager.getConnection(adminUrl);
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException e) {
            throw new IllegalStateException("Sandbox database statement failed: " + sql, e);
        }
    }
}
