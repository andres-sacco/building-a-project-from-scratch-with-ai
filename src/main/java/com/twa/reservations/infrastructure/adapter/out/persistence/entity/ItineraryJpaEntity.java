package com.twa.reservations.infrastructure.adapter.out.persistence.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.JoinTable;
import jakarta.persistence.ManyToMany;
import jakarta.persistence.OrderColumn;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * The {@code itinerary} table.
 *
 * <p>The relationship with the segments is mapped with {@code @ManyToMany} over
 * the join table {@code itinerary_segment} and {@code @OrderColumn}: that
 * {@code leg_order} column is part of the join table's primary key, so the order of
 * the legs is guaranteed by the data model and not by the order in which the
 * database returns the rows.
 *
 * <p>It is {@code @ManyToMany} and not {@code @OneToMany} because the same
 * segment belongs to several itineraries; that is also why there is no delete
 * cascade to the segment.
 */
@Entity
@Table(name = "itinerary")
public class ItineraryJpaEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "price", nullable = false, precision = 10, scale = 2)
    private BigDecimal price;

    @Column(name = "currency", nullable = false, length = 3)
    private String currency;

    @ManyToMany(fetch = FetchType.LAZY)
    @JoinTable(
            name = "itinerary_segment",
            joinColumns = @JoinColumn(name = "itinerary_id"),
            inverseJoinColumns = @JoinColumn(name = "segment_id"))
    @OrderColumn(name = "leg_order")
    private List<SegmentJpaEntity> segments = new ArrayList<>();

    protected ItineraryJpaEntity() {
        // Required by JPA.
    }

    public ItineraryJpaEntity(Long id, BigDecimal price, String currency, List<SegmentJpaEntity> segments) {
        this.id = id;
        this.price = price;
        this.currency = currency;
        this.segments = new ArrayList<>(segments);
    }

    public Long getId() {
        return id;
    }

    public BigDecimal getPrice() {
        return price;
    }

    public String getCurrency() {
        return currency;
    }

    public List<SegmentJpaEntity> getSegments() {
        return segments;
    }
}
