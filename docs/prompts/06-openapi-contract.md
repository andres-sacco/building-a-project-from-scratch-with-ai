# 06 — API contract (OpenAPI 3.0)

**Stage:** API design

**Expected output:** Valid OpenAPI 3.0 YAML document

---

## Role

Act as an API designer who is an expert in OpenAPI v3.

## Context

I am building a flight reservation system (backend) that lets users create, read, update and delete/cancel reservations.

The main entities are: **Reservation**, **Itinerary**, **Passenger** and **User**. An itinerary is made up of ordered segments (origin, destination, airline, flight date) and has a price with its currency; a reservation has one itinerary and N passengers, and belongs to a single user.

The use cases to expose are: create a reservation, get a reservation, list reservations, update a reservation and delete/cancel a reservation.

The API will be consumed by multiple different frontends (web, mobile and potentially external partners), so the contract must be generic and stable: it cannot reflect internal persistence details or be tied to a particular client.

## Task

Generate the full OpenAPI specification of the required endpoints, including paths, operations, parameters, request and response bodies, and the `schemas` of the resources and the errors.

## Constraints

- Follow REST conventions (plural resources, HTTP verbs with their semantics, no verbs in the URL).
- Use the correct HTTP status codes: **200**, **201**, **400**, **404**, **409**.
- The contract must not expose the domain model as is: the schemas belong to the API and must be able to evolve without dragging the internal model along.

## Output format

A valid OpenAPI 3.0 YAML document.
