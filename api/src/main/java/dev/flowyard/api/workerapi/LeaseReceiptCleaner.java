package dev.flowyard.api.workerapi;

import dev.flowyard.api.leader.LeaderTask;
import java.time.Duration;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The leader's loop {@value #LOOP}: deletes lease receipts (ADR 0012, deviation 27) that no repeat can need any more.
 * A worker repeats a call until it has to give its lease up, so a receipt is kept for ten minutes, or twice the lease
 * when that is longer, after its last change that counts; the receipt of an attempt still running is always kept,
 * because it numbers the attempt's log batches. Runs on every leader, also when the worker API is off there: another
 * replica may serve it.
 */
public class LeaseReceiptCleaner implements LeaderTask {

    public static final String LOOP = "worker-receipts";

    private static final Logger log = LoggerFactory.getLogger(LeaseReceiptCleaner.class);
    private static final Duration INTERVAL = Duration.ofSeconds(60);
    private static final Duration MIN_AGE = Duration.ofMinutes(10);
    private static final int BATCH = 5000;

    private static final String DELETE = """
            DELETE FROM worker_lease_receipt WHERE lease_token = ANY (ARRAY(
                SELECT r.lease_token FROM worker_lease_receipt r
                WHERE r.touched_at < now() - :ageMillis * interval '1 millisecond'
                  AND NOT EXISTS (SELECT 1 FROM task_instance t
                                  WHERE t.id = r.task_id AND t.lease_token = r.lease_token AND t.state = 'RUNNING')
                ORDER BY r.touched_at LIMIT :batch))""";

    private final JdbcClient jdbc;
    private final Duration age;
    private final int batch;

    public LeaseReceiptCleaner(JdbcClient jdbc, Duration leaseDuration) {
        this(jdbc, leaseDuration, BATCH);
    }

    LeaseReceiptCleaner(JdbcClient jdbc, Duration leaseDuration, int batch) {
        this.jdbc = jdbc;
        Duration twoLeases = leaseDuration.multipliedBy(2);
        this.age = twoLeases.compareTo(MIN_AGE) > 0 ? twoLeases : MIN_AGE;
        this.batch = batch;
    }

    @Override
    public String loopName() {
        return LOOP;
    }

    @Override
    public Duration interval() {
        return INTERVAL;
    }

    @Override
    public void pass(BooleanSupplier proceed) {
        long total = 0;
        int deleted = batch;
        while (deleted == batch && proceed.getAsBoolean()) {
            deleted = jdbc.sql(DELETE).param("ageMillis", age.toMillis()).param("batch", batch).update();
            total += deleted;
        }
        if (total > 0) {
            log.debug("Deleted {} lease receipts", total);
        }
    }
}
