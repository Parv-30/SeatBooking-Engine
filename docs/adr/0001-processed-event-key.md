# ADR 0001: processed_event key changed to (consumer, event_id) in one step

Status: accepted (controller ruling, 2026-12-06)

## Context
The first Seat build keyed `processed_event` on `event_id` alone and its inbox used `ON CONFLICT (event_id)`. A second consumer (booking.events) of the same eventId would then be silently skipped, which breaks project-rules.md invariant 8 (each consumer deduplicates on its own). The key had to become `(consumer, event_id)`.

## Decision
Migration `services/seat/migrations/0004_lifecycle.sql` drops the old primary key and adds `(consumer, event_id)` in one transaction, and `inbox.Do` uses `ON CONFLICT (consumer, event_id)`.

## Consequence
Migration 0004 is NOT rolling-update compatible with the previous build: that build's `ON CONFLICT (event_id)` has no matching unique index afterwards and fails. Accepted because nothing is deployed yet (the previous build never ran outside development), so migration and code ship together.

## Rule for the future
Once anything is deployed, every migration must follow expand/contract: add the new structure while the old build still works (expand), ship code that uses it, and remove the old structure only in a later release (contract). A change like this one would then keep a unique index on `event_id` until the old build is gone.
