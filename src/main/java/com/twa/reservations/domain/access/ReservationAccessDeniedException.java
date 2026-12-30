package com.twa.reservations.domain.access;

import com.twa.reservations.domain.exception.DomainException;

/**
 * The requester asked for something they are not entitled to, and telling
 * them reveals nothing they did not already know.
 *
 * <p>It is the rare case: the general rule is that someone else's resource
 * behaves as nonexistent (see {@link ReservationAccessPolicy}). This exception
 * is used only when the rejection does not work as an oracle (asking for
 * another user's list, for example), and the adapter translates it into a 403.
 */
public class ReservationAccessDeniedException extends DomainException {

    public ReservationAccessDeniedException(String message) {
        super(message);
    }
}
