package dev.flowyard.api.events;

import static org.assertj.core.api.Assertions.assertThat;

import dev.flowyard.api.leader.Fixtures;
import dev.flowyard.api.leader.Leadership;
import dev.flowyard.api.leader.LoopPasses;
import dev.flowyard.api.leader.TestDatabases;
import dev.flowyard.api.leader.TestDatabases.Db;
import dev.flowyard.api.leader.Term;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The outbox cleaner deletes only while this replica leads (ADR 0007, test 11): a non-leader pass deletes nothing,
 * and the first pass of a new term only takes a snapshot, even when an earlier term left one behind.
 */
class LeaderOnlyCleanerIT {

    /** A leadership whose term the test sets. */
    static final class Switchable implements Leadership {
        volatile Term term;

        @Override
        public Term term() {
            return term;
        }

        @Override
        public String instanceId() {
            return "test";
        }
    }

    private Db db;
    private final Switchable leadership = new Switchable();
    private OutboxCleaner cleaner;

    @BeforeEach
    void setUp() {
        db = TestDatabases.create();
        EventsProperties properties = new EventsProperties(true, Duration.ofSeconds(15), 1024, 10,
                Duration.ofMillis(50), Duration.ofMillis(500), Duration.ofMillis(20), Duration.ofMillis(200),
                Duration.ZERO, Duration.ofSeconds(2), 1_000, 10);
        cleaner = new OutboxCleaner(db.jdbc(), properties, new SimpleMeterRegistry(), leadership,
                new LoopPasses(new SimpleMeterRegistry()));
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    private void event() {
        db.jdbc().update("INSERT INTO event_outbox (payload) VALUES ('{\"type\":\"test\"}')");
    }

    private long rows() {
        return db.jdbc().queryForObject("SELECT count(*) FROM event_outbox", Long.class);
    }

    @Test
    void aStandbyDeletesNothing() {
        event();
        leadership.term = null;
        assertThat(cleaner.pass()).isZero();
        assertThat(cleaner.pass()).isZero();
        assertThat(rows()).isEqualTo(1);

        Term ended = Fixtures.term(1);
        Fixtures.end(ended);
        leadership.term = ended;
        assertThat(cleaner.pass()).isZero();
        assertThat(cleaner.pass()).isZero();
        assertThat(rows()).isEqualTo(1);
    }

    @Test
    void aNewTermsFirstPassDeletesNothing() {
        event();
        leadership.term = Fixtures.term(1);
        assertThat(cleaner.pass()).as("first pass of term 1 takes its snapshot").isZero();
        event();
        // Term 1 ends, term 2 begins on this replica: the snapshot of term 1 is not used.
        leadership.term = Fixtures.term(2);
        assertThat(cleaner.pass()).as("first pass of term 2").isZero();
        assertThat(rows()).isEqualTo(2);
        assertThat(cleaner.pass()).as("second pass of term 2").isEqualTo(2);
        assertThat(rows()).isZero();
    }

    @Test
    void losingTheTermBetweenPassesDiscardsTheSnapshot() {
        event();
        leadership.term = Fixtures.term(5);
        assertThat(cleaner.pass()).isZero();
        leadership.term = null;
        assertThat(cleaner.pass()).isZero();
        leadership.term = Fixtures.term(5);
        assertThat(cleaner.pass()).as("back as leader: a fresh first pass").isZero();
        assertThat(cleaner.pass()).isEqualTo(1);
    }
}
