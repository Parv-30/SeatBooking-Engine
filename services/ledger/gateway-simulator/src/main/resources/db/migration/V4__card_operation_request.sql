-- What a key was first used for, so that the same key with another amount or charge is refused
-- instead of being answered with the earlier result.
ALTER TABLE sim_operation ADD COLUMN request text NOT NULL DEFAULT '';
-- At most one attempt of an operation ever succeeds: the last line behind OperationStore.
CREATE UNIQUE INDEX sim_operation_one_success ON sim_operation (scope) WHERE status = 'SUCCEEDED';
