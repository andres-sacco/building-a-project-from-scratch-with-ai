# 04 — Data model normalized up to 3NF

**Stage:** Data modeling

**Expected output:** Described entity-relationship diagram + DDL script

---

## Role

Act as a data modeling specialist.

## Context

The business entities are: Reservation, Itinerary, Segment (origin/destination/airline/date), Passenger (first name, last name, date of birth) and User.

A reservation has one itinerary and N passengers, and belongs to a single user; segments can be repeated across different itineraries. In addition, an Itinerary has a given price.

## Task

Design the data model normalized up to 3NF.

## Constraints

- Relational database engine.
- Up to 100k records per entity.
- It must support concurrent writes without creating duplicate reservations.

## Output format

A described entity-relationship diagram and a DDL script that creates the tables.
