-- ============================================================
-- V2__constraints.sql
-- Constraints that Hibernate does NOT generate (D23): EXCLUDE + CHECK.
-- This is why we use Flyway: these live ONLY here, versioned.
-- ============================================================

-- ---- btree_gist extension ----
-- The EXCLUDE constraint needs a GiST index. The "=" operator (for employee_id)
-- is not normally supported by GiST; btree_gist adds that support.
-- IF NOT EXISTS: idempotent, does not fail if it already exists.
CREATE EXTENSION IF NOT EXISTS btree_gist;

-- ---- no_overlap: database-level prevention of overlapping appointments (D19, D84) ----
-- The FINAL safety net against race conditions. The Java check (step 5) only sees
-- committed data, so two concurrent transactions can BOTH pass it.
-- The constraint is enforced at commit time (global view) -> SQLSTATE 23P01.
--
-- How it works:
--   employee_id WITH =        -> same employee
--   tstzrange(...) WITH &&    -> time ranges that overlap
--   A row is rejected if BOTH are true at the same time for two rows.
-- tstzrange is half-open [starts, ends) -> 10:00-10:30 and 10:30-11:00 do NOT overlap (D63).
-- WHERE: only statuses that "take up" time (D50/blocksTime); cancelled ones free the slot.
ALTER TABLE appointments ADD CONSTRAINT no_overlap
    EXCLUDE USING gist (
        employee_id WITH =,
        tstzrange(starts_at, ends_at) WITH &&
    ) WHERE (status IN ('PENDING', 'CONFIRMED', 'COMPLETED'));

-- ---- CHECK constraints (last layer of validation, D45) ----
-- The database is the last guard. The DTO and the service check first, but the database
-- guarantees that NO path (not even manual SQL) can break the rule.

-- rating 1-5 (D37)
ALTER TABLE reviews ADD CONSTRAINT rating_range
    CHECK (rating BETWEEN 1 AND 5);

-- working hours: start before end
ALTER TABLE working_hours ADD CONSTRAINT wh_time_order
    CHECK (start_time < end_time);

-- time off: start before end
ALTER TABLE time_off ADD CONSTRAINT to_time_order
    CHECK (starts_at < ends_at);