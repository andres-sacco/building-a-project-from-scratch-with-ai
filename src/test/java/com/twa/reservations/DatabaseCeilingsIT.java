package com.twa.reservations;

import static org.assertj.core.api.Assertions.assertThat;

import com.twa.reservations.support.AbstractPostgresIT;
import com.zaxxer.hikari.HikariDataSource;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.DataSourceUnwrapper;

/**
 * The database-side ceilings are really in place, not just written down.
 *
 * <p>The finding was that there were none: no {@code statement_timeout}, no
 * {@code @Transactional(timeout)}, and a {@code connection-timeout} of three
 * seconds. The {@code connection-timeout} bounds the wait <em>for</em> a
 * connection, not the use of the one already taken: a slow database held the
 * twenty connections with no cutoff and the whole API went down, including the
 * {@code GET}s that did not touch the slow table.
 *
 * <p>The other side (that every transactional method declares its ceiling) is
 * an ArchUnit rule, because that can be verified without starting anything.
 */
@DisplayName("Database-side ceilings")
class DatabaseCeilingsIT extends AbstractPostgresIT {

    @Autowired
    private DataSource dataSource;

    @Test
    @DisplayName("the driver applies statement_timeout: it is the cutoff that covers the flush and the commit")
    void theDriverAppliesAStatementTimeout() {
        // It goes in the driver and not only in 'jakarta.persistence.query.timeout'
        // because that property covers neither the flush nor the commit, which
        // is exactly where a slow database hits.
        String timeout = jdbcTemplate.queryForObject("SHOW statement_timeout", String.class);

        assertThat(timeout)
                .as("without this, a slow statement holds its connection without limit")
                .isEqualTo("2s");
    }

    @Test
    @DisplayName("the wait for a connection is one second: rejecting is better than growing the queue")
    void theConnectionTimeoutIsOneSecond() {
        HikariDataSource hikari =
                DataSourceUnwrapper.unwrap(dataSource, HikariDataSource.class, HikariDataSource.class);

        assertThat(hikari).isNotNull();
        assertThat(hikari.getConnectionTimeout())
                .as("with 20 connections and indexed queries, waiting 3 s means hundreds of requests "
                        + "ahead in the queue")
                .isEqualTo(1_000L);
    }
}
