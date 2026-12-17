# ReserveHub - Concurrent Reservation API

**Status: Planned.** This repository contains the project proposal only. Implementation has not started.

## Objective

Prevent two customers from booking the same seat while allowing temporary holds during checkout.

## Proposed technology stack

Go, PostgreSQL, OpenAPI and k6

## Planned architecture

The API will lock a seat row inside a database transaction and check hold ownership and expiry before confirmation. A cleanup worker will reclaim expired holds.

## Planned features

- Create time-limited holds for a specific event and seat.
- Confirm or cancel a hold with retry-safe requests.
- Simulate simultaneous bookings and check for a single winner.
