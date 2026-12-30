package com.twa.reservations.infrastructure.jdbc;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * Conversion between {@link Instant} and {@code TIMESTAMP} columns without a
 * time zone, <b>always in UTC</b>.
 *
 * <h2>Why it is needed and {@code java.sql.Timestamp} is not enough</h2>
 * The columns of the data model are {@code TIMESTAMP} without a time zone and
 * store UTC. Hibernate complies because
 * {@code spring.jpa.properties.hibernate.jdbc.time_zone: UTC} tells it to, but
 * <b>{@code JdbcTemplate} does not read that property</b>: a
 * {@code Timestamp.from(instant)} is written with the wall-clock
 * representation of the JVM's default time zone.
 *
 * <p>The result is silent and nasty: the application stays consistent with
 * itself (it writes and compares with the same offset, and the driver also
 * sets the JVM time zone on the session, so a {@code now()} from the
 * <em>pool</em> matches too) and becomes inconsistent with everything else. A
 * row of {@code outbox_message} and one of {@code reservation} written in the same
 * second show different times; a {@code psql} from the container (or any
 * operations query that compares with {@code now()}) gives a wrong result by
 * the offset of the application server's time zone. Right in the tables where
 * the manual query is the documented procedure to drain the dead letter.
 *
 * <p>{@link LocalDateTime} has no time zone, so the driver writes it and reads
 * it as is, without converting anything. Going through it, what ends up in the
 * column is UTC whatever the JVM time zone is, which is the only property
 * needed.
 */
public final class Utc {

    private Utc() {}

    /** Parameter for a {@code TIMESTAMP} without a time zone, in UTC. */
    public static LocalDateTime param(Instant instant) {
        return instant == null ? null : LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    /** Reads a {@code TIMESTAMP} without a time zone, interpreting it as UTC. */
    public static Instant read(ResultSet resultSet, String column) throws SQLException {
        LocalDateTime value = resultSet.getObject(column, LocalDateTime.class);
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }
}
