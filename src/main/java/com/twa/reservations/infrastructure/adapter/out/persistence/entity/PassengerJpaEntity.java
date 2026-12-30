package com.twa.reservations.infrastructure.adapter.out.persistence.entity;

import com.twa.reservations.infrastructure.security.crypto.EncryptedStringConverter;
import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDate;

/**
 * The {@code passenger} table.
 *
 * <p>The document is {@code UNIQUE} and nullable: it is the natural key that
 * allows recognizing the same passenger in a later reservation instead of
 * duplicating them.
 */
@Entity
@Table(name = "passenger")
public class PassengerJpaEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "first_name", nullable = false, length = 100)
    private String firstName;

    @Column(name = "last_name", nullable = false, length = 100)
    private String lastName;

    @Column(name = "birth_date", nullable = false)
    private LocalDate birthDate;

    /**
     * Passenger document, encrypted in the column.
     *
     * <p>Two changes from the previous version, and both are about security:
     *
     * <ul>
     *   <li>It is no longer {@code unique}. The {@code UNIQUE} turned creation
     *       into an oracle: by sending someone else's document, the response
     *       returned the real name and birth date of its holder, because the
     *       adapter reused the existing row.</li>
     *   <li>It is encrypted (AES-256-GCM). A {@code pg_dump} of this table was a
     *       plaintext PII dump, and the backup inherited the problem.</li>
     * </ul>
     *
     * <p>The length goes up to 512 because the stored value is
     * {@code v1:} + Base64(IV ‖ ciphertext ‖ tag), not the document.
     */
    @Column(name = "document_number", length = 512)
    @Convert(converter = EncryptedStringConverter.class)
    private String documentNumber;

    protected PassengerJpaEntity() {
        // Required by JPA.
    }

    public PassengerJpaEntity(Long id, String firstName, String lastName, LocalDate birthDate, String documentNumber) {
        this.id = id;
        this.firstName = firstName;
        this.lastName = lastName;
        this.birthDate = birthDate;
        this.documentNumber = documentNumber;
    }

    public Long getId() {
        return id;
    }

    public String getFirstName() {
        return firstName;
    }

    public String getLastName() {
        return lastName;
    }

    public LocalDate getBirthDate() {
        return birthDate;
    }

    public String getDocumentNumber() {
        return documentNumber;
    }
}
