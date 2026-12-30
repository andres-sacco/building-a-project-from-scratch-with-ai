package com.twa.reservations.application.port.in;

import java.time.LocalDate;

/**
 * Passenger data as the use case receives it.
 *
 * @param documentNumber can be null: the data model accepts passengers
 *                       without a document on file
 */
public record PassengerData(String firstName, String lastName, LocalDate birthDate, String documentNumber) {}
