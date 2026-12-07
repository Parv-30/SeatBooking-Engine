-- The default privileges of the init script give the app role DML on every table the owner creates,
-- the Flyway history included. Rows deleted or forged there would break or skip a later migration.
REVOKE INSERT, UPDATE, DELETE ON flyway_schema_history FROM notification_app;
