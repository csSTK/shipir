package dev.bethge.shipir;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Shared test baseline: a throwaway PostgreSQL 16 database wired in as the datasource.
 * Integration tests add {@code @Import(PostgresTestConfiguration.class)}.
 *
 * <p>Default: a Testcontainers {@code postgres:16-alpine} container, which needs a running Docker daemon (CI, local).
 * If the environment variable {@code TASKPOD_POSTGRES_JDBC_URL} is set (sandbox without Docker), no container is
 * started: each Spring context gets its own empty database on that PostgreSQL server (created on startup, dropped
 * when the context closes), and Flyway migrates it as usual. See {@link TestDatabase}.
 */
@TestConfiguration(proxyBeanMethods = false)
public class PostgresTestConfiguration {

    @Bean
    @ServiceConnection
    @Conditional(NoSandboxServer.class)
    PostgreSQLContainer postgresContainer() {
        return new PostgreSQLContainer("postgres:16-alpine");
    }

    @Bean(destroyMethod = "stop")
    @Conditional(SandboxServer.class)
    TestDatabase sandboxDatabase() {
        return TestDatabase.create().start();
    }

    @Bean
    @Conditional(SandboxServer.class)
    DynamicPropertyRegistrar sandboxDatasource(TestDatabase database) {
        return registry -> {
            registry.add("spring.datasource.url", database::getJdbcUrl);
            registry.add("spring.datasource.username", database::getUsername);
            registry.add("spring.datasource.password", database::getPassword);
            // the server allows ~100 connections and every cached Spring context has a pool: keep idle contexts at zero
            registry.add("spring.datasource.hikari.maximum-pool-size", () -> "10");
            registry.add("spring.datasource.hikari.minimum-idle", () -> "0");
            registry.add("spring.datasource.hikari.idle-timeout", () -> "10000");
        };
    }

    static class SandboxServer implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return TestDatabase.usesSandboxServer();
        }
    }

    static class NoSandboxServer implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return !TestDatabase.usesSandboxServer();
        }
    }
}
