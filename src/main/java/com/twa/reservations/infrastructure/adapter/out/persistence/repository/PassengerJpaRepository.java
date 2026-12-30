package com.twa.reservations.infrastructure.adapter.out.persistence.repository;

import com.twa.reservations.infrastructure.adapter.out.persistence.entity.PassengerJpaEntity;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * Passenger persistence.
 *
 * <p>There is no {@code findByDocumentNumber} or {@code insertIfAbsent}
 * anymore: global deduplication by document was removed (T-06), and it is no
 * longer possible either. The document is stored encrypted with a random IV,
 * so two writes of the same value produce different columns. Each reservation
 * writes its own passengers.
 */
public interface PassengerJpaRepository extends JpaRepository<PassengerJpaEntity, Long> {}
