package com.twa.reservations;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Application entry point.
 *
 * <p>It is the only thing that lives in the root package: component scanning
 * starts here and reaches the three layers (domain, application, and
 * infrastructure).
 */
@SpringBootApplication
public class ReservationsApplication {

    public static void main(String[] args) {
        SpringApplication.run(ReservationsApplication.class, args);
    }
}
