package dev.flowyard.common.execution;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The execution locking (ADR 0004) relies on READ COMMITTED: every statement takes a new snapshot, so a promotion
 * issued after its child locks sees every co-parent that committed before, and a post-commit finish check sees
 * every committed success. Under REPEATABLE READ or SERIALIZABLE the transaction keeps its first snapshot and a
 * promotion can be lost. Workers and the API check the default isolation of their connections at startup.
 *
 * <p>The check covers the datasource default, which is what every execution transaction runs at: no code sets a
 * stricter level per transaction ({@code TransactionTemplate#setIsolationLevel}, {@code @Transactional(isolation)},
 * {@code SET TRANSACTION}). The explicit levels in the code base are the workflow registration (READ COMMITTED
 * itself) and the read-only run history snapshot read (REPEATABLE READ, which writes nothing and promotes nothing).
 */
public final class IsolationGuard {

    private static final System.Logger log = System.getLogger(IsolationGuard.class.getName());

    static final String READ_COMMITTED = "read committed";

    private IsolationGuard() {
    }

    /** The isolation level a new transaction on this connection source runs at, e.g. {@code read committed}. */
    public static String transactionIsolation(JdbcClient jdbc) {
        return jdbc.sql("SELECT current_setting('transaction_isolation')").query(String.class).single();
    }

    /** Throws when new transactions would not run at READ COMMITTED. */
    public static void requireReadCommitted(JdbcClient jdbc) {
        requireReadCommitted(transactionIsolation(jdbc));
    }

    /** Pauses between startup attempts while the database cannot be reached (about 15 s in all). */
    static final List<Duration> STARTUP_RETRY_DELAYS = List.of(Duration.ofSeconds(1), Duration.ofSeconds(2),
            Duration.ofSeconds(4), Duration.ofSeconds(8));
    /** Pause between the background attempts once the startup attempts are used up. */
    static final Duration RECHECK_INTERVAL = Duration.ofSeconds(10);

    /** Waits between attempts; replaced in tests. */
    @FunctionalInterface
    interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    /**
     * Startup check: like {@link #requireReadCommitted}, but a database that cannot be reached is retried. A wrong
     * isolation level always fails startup. The check is tried up to {@link #STARTUP_RETRY_DELAYS} more times with
     * backoff; if the database is still unreachable after that, the process starts anyway (it waits for the
     * database like every other component) and a background thread repeats the check every
     * {@link #RECHECK_INTERVAL} until the database answers. A wrong level found that way is logged and ends the
     * process with exit status 1.
     */
    public static void verifyAtStartup(JdbcClient jdbc) {
        verifyAtStartup(() -> transactionIsolation(jdbc), STARTUP_RETRY_DELAYS, RECHECK_INTERVAL,
                IsolationGuard::sleep, IsolationGuard::exitOnLateMismatch);
    }

    /**
     * The check behind {@link #verifyAtStartup(JdbcClient)}. Returns the background re-check thread, or null when
     * the level was verified during startup.
     */
    static Thread verifyAtStartup(Supplier<String> level, List<Duration> retryDelays, Duration recheckInterval,
            Sleeper sleeper, Consumer<IllegalStateException> onLateMismatch) {
        for (int attempt = 0; ; attempt++) {
            try {
                requireReadCommitted(level.get());
                return null;
            } catch (DataAccessException e) {
                if (attempt >= retryDelays.size()) {
                    log.log(System.Logger.Level.WARNING, "Could not verify the transaction isolation level ("
                            + e.getMessage() + "); checking again every " + recheckInterval
                            + " until the database answers");
                    break;
                }
                Duration delay = retryDelays.get(attempt);
                log.log(System.Logger.Level.INFO, "Database not reachable for the isolation check ("
                        + e.getMessage() + "); retrying in " + delay);
                try {
                    sleeper.sleep(delay);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while verifying the transaction isolation level",
                            interrupted);
                }
            }
        }
        return Thread.ofPlatform().daemon().name("isolation-guard").start(() -> {
            while (true) {
                try {
                    sleeper.sleep(recheckInterval);
                    requireReadCommitted(level.get());
                    log.log(System.Logger.Level.INFO, "Transaction isolation level verified: read committed");
                    return;
                } catch (DataAccessException e) {
                    log.log(System.Logger.Level.DEBUG, "Isolation check still failing: " + e.getMessage());
                } catch (IllegalStateException e) {
                    log.log(System.Logger.Level.ERROR, e.getMessage());
                    onLateMismatch.accept(e);
                    return;
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
    }

    private static void requireReadCommitted(String level) {
        String normalized = level.toLowerCase(Locale.ROOT);
        if (!READ_COMMITTED.equals(normalized)) {
            throw new IllegalStateException("Database transactions run at " + normalized + ", but task execution "
                    + "requires read committed (see docs/adr/0004-completion-without-run-lock.md); check "
                    + "default_transaction_isolation of the database and role");
        }
    }

    private static void sleep(Duration duration) throws InterruptedException {
        Thread.sleep(duration);
    }

    private static void exitOnLateMismatch(IllegalStateException mismatch) {
        // Not from a shutdown hook: System.exit runs the hooks (graceful shutdown of the application context).
        System.exit(1);
    }
}
