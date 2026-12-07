package com.ledger.ledgerservice.testsupport;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.concurrent.Future;

/**
 * A second database session with an open transaction, to force one exact interleaving: take a lock,
 * start the code under test, wait until Postgres reports it blocked on this session, then commit.
 */
public final class BlockingSession implements AutoCloseable {

    private final Connection connection;

    public BlockingSession(DataSource dataSource) throws SQLException {
        connection = dataSource.getConnection();
        connection.setAutoCommit(false);
    }

    public void run(String sql, Object... args) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                statement.setObject(i + 1, args[i]);
            }
            statement.execute();
        }
    }

    public void awaitBlocked(Future<?> blocked) throws Exception {
        String sql = "SELECT count(*) FROM pg_stat_activity WHERE pg_backend_pid() = ANY(pg_blocking_pids(pid))";
        long deadline = System.nanoTime() + 30_000_000_000L;
        while (System.nanoTime() < deadline && !blocked.isDone()) {
            try (PreparedStatement statement = connection.prepareStatement(sql);
                 ResultSet result = statement.executeQuery()) {
                result.next();
                if (result.getInt(1) > 0) {
                    return;
                }
            }
            Thread.onSpinWait();
        }
        throw new AssertionError("The other session never waited on this one");
    }

    public void commit() throws SQLException {
        connection.commit();
    }

    @Override
    public void close() throws SQLException {
        try {
            connection.rollback();
        } finally {
            connection.close();
        }
    }
}
