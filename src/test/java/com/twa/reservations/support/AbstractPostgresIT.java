package com.twa.reservations.support;

import java.time.Instant;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Base for the integration tests: real PostgreSQL in Docker.
 *
 * <p>A real database is used instead of H2 because what has to be validated is
 * exactly what is specific to PostgreSQL: the Flyway migrations, the
 * {@code UNIQUE} constraints that support idempotency, the
 * {@code INSERT ... ON CONFLICT} and the behavior of {@code TIMESTAMP} without
 * time zone. With an in-memory database, these tests would pass without
 * testing any of that.
 *
 * <p>The container starts only once for all the integration tests
 * (<em>singleton container</em> pattern): starting one per class would multiply
 * the build time without adding isolation, because the state is cleaned in
 * each test.
 *
 * <p>These tests run in the {@code verify} phase (failsafe), not in
 * {@code test}: {@code mvn test} stays fast and without Docker.
 */
@SpringBootTest(
        properties = {
            // Dispatch is triggered by hand in the tests, so it does not compete with the assertions.
            "reservations.outbox.dispatch-enabled=false",
            // And so is the purge: a cron running in the middle of a test would
            // delete the rows it is asserting on.
            "reservations.outbox.purge-enabled=false",
            // The outbox gauges cache their snapshot for a few seconds so that
            // monitoring does not turn into load on the database. Here the test
            // writes and reads in the same millisecond, so the window has to be
            // zero: it is the same reason the paginated total is cached for 1ms.
            "reservations.outbox.metrics-cache=0",
            // Messaging off: the publisher is the one that only logs. The build
            // cannot depend on a running broker, and this verifies on every run
            // that the application starts and works without it (which is an
            // explicit design constraint). The tests that do need a real broker
            // start it with Testcontainers and turn it on themselves.
            "reservations.messaging.enabled=false",
            "reservations.messaging.declare-consumer-topology=false",
            "reservations.messaging.consumer-enabled=false",
            // Flyway creates the schema; Hibernate validates that the mapping matches.
            "spring.jpa.hibernate.ddl-auto=validate",
            // City master data: the in-memory stub. The build cannot depend on the
            // catalog service being up; what has to be tested here is the flow
            // against PostgreSQL, and the HTTP translation already has its tests.
            "reservations.airport-catalog.base-url=",
            // In-memory cache, for the same reason: the build cannot depend on a
            // running Redis. This also verifies on every run that the application
            // starts and works without the distributed cache, which is an
            // explicit design constraint.
            "reservations.cache.redis.enabled=false",
            // The total of a page is cached for 45 seconds and is not
            // invalidated: it is a hint for the UI, not an invariant, and that is
            // an explicit design decision. But in the tests the context is shared
            // and the database is truncated behind the cache, so a cached total
            // from a previous test would make the result of the next one depend
            // on the execution order. With a 1ms TTL the cache exists (its
            // metrics are still counted) and it never hits between tests.
            "reservations.cache.reservation-count-ttl=1ms",
            // HMAC tokens signed with the development key: this is what lets the
            // integration test exercise the whole chain (signature, claims,
            // conversion to Actor, per-resource authorization) without depending
            // on a running identity provider. Same criterion as with Redis and
            // the catalog.
            "reservations.security.jwt.dev-tokens=true",
            // The quota is tested separately: a per-process counter shared across
            // the tests would make the result depend on the execution order.
            "reservations.security.rate-limit.enabled=false",
            // Turned on on purpose: what has to be verified is not that they are
            // off (that is the default in application.yml) but that, when an
            // environment decides to publish them, they really work and what the
            // UI executes still requires a token.
            "springdoc.api-docs.enabled=true",
            "springdoc.swagger-ui.enabled=true",
            // Actuator goes back to the application port only for the tests:
            // MockMvc starts a single simulated servlet context and cannot send
            // requests to two ports. That in production it goes to a separate
            // management port is a deployment decision, not a code one, and that
            // is why no test covers it: the manifest that does not publish that
            // port covers it.
            "management.server.port="
        })
public abstract class AbstractPostgresIT {

    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
                    DockerImageName.parse("postgres:17-alpine"))
            .withDatabaseName("reservations")
            .withUsername("reservations")
            .withPassword("reservations");

    static {
        POSTGRES.start();
    }

    /** Deletion order: first the tables that reference others. */
    private static final String TRUNCATE_ALL = """
            TRUNCATE TABLE audit_log, reservation_passenger, reservation, itinerary_segment, itinerary,
                           segment, passenger, app_user,
                           outbox_message, processed_message, notification_delivery
            RESTART IDENTITY CASCADE
            """;

    @Autowired
    protected JdbcTemplate jdbcTemplate;

    private TransactionTemplate transactionTemplate;

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    void setTransactionManager(PlatformTransactionManager transactionManager) {
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    @BeforeEach
    void resetDatabase() {
        jdbcTemplate.execute(TRUNCATE_ALL);
    }

    /**
     * Runs the action inside a transaction, like a use case does.
     *
     * <p>It matters for the adapter tests: optimistic locking and
     * {@code ON CONFLICT} only behave as in production if the read and the
     * write share a transaction.
     */
    protected <T> T inTransaction(Supplier<T> action) {
        return transactionTemplate.execute(status -> action.get());
    }

    protected void inTransaction(Runnable action) {
        inTransaction(() -> {
            action.run();
            return null;
        });
    }

    /** Creates a user and returns its id. The reservation needs one because of the foreign key. */
    protected long insertUser(String email) {
        return jdbcTemplate.queryForObject(
                "INSERT INTO app_user (email, first_name, last_name, created_at) VALUES (?, ?, ?, ?) RETURNING id",
                Long.class,
                email,
                "Ana",
                "Pérez",
                java.sql.Timestamp.from(Instant.now()));
    }

    /**
     * Audit rows of an action.
     *
     * <p>{@code TRUNCATE} does not fire the trigger that makes the table
     * append-only ({@code BEFORE DELETE} triggers do not run on a truncate), so
     * the tests can clean it between runs without lowering the protection.
     */
    protected long countAudit(String action) {
        Long count = jdbcTemplate.queryForObject("SELECT count(*) FROM audit_log WHERE action = ?", Long.class, action);
        return count == null ? 0L : count;
    }

    /**
     * {@code now()} in UTC, for the raw SQL of the tests.
     *
     * <p>The {@code TIMESTAMP} columns without time zone store UTC, and the
     * driver sets the JVM time zone in the session: a bare {@code now()} would
     * write the local wall-clock time and be offset from what the application
     * wrote. It is the same offset that {@code Utc} avoids in the adapters.
     */
    protected static final String NOW_UTC = "(now() AT TIME ZONE 'UTC')";

    /** Outbox messages in the given status. */
    protected long countOutbox(String status) {
        Long count =
                jdbcTemplate.queryForObject("SELECT count(*) FROM outbox_message WHERE status = ?", Long.class, status);
        return count == null ? 0L : count;
    }

    /** Types of the outbox messages in that status, in sequence order. */
    protected java.util.List<String> outboxTypes(String status) {
        return jdbcTemplate.queryForList(
                "SELECT type FROM outbox_message WHERE status = ? ORDER BY sequence", String.class, status);
    }

    protected long countRows(String table) {
        Long count = jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Long.class);
        return count == null ? 0L : count;
    }
}
