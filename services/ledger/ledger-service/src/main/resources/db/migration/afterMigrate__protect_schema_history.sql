-- Where a separate runtime role exists (SeatFlow's deployment), its default privileges also cover the
-- Flyway history; rows deleted or forged there would break or skip a later migration. The standalone
-- stack and the tests have no such role, so this does nothing there.
DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ledger_app') THEN
    REVOKE INSERT, UPDATE, DELETE ON flyway_schema_history FROM ledger_app;
  END IF;
END
$$;
