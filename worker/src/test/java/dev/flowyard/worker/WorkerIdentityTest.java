package dev.flowyard.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class WorkerIdentityTest {

    @Test
    void usesConfiguredIdWhenPresent() {
        assertThat(WorkerIdentity.resolve(" worker-a ", "host", 42)).isEqualTo("worker-a");
    }

    @Test
    void derivesIdFromHostAndPidWhenBlank() {
        assertThat(WorkerIdentity.resolve("", "host", 42)).isEqualTo("host-42");
        assertThat(WorkerIdentity.resolve(null, "host", 42)).isEqualTo("host-42");
    }

    @Test
    void identityIsStableForTheProcess() {
        WorkerIdentity identity = new WorkerIdentity(WorkerProperties.withId(null));
        assertThat(identity.id()).isEqualTo(identity.id()).endsWith("-" + ProcessHandle.current().pid());
    }

    @Test
    void refusesIdsWithAColonWhichBelongToRemoteWorkers() {
        assertThatThrownBy(() -> WorkerIdentity.resolve("pool:w1", "host", 42))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("must not contain ':'");
        assertThatThrownBy(() -> WorkerIdentity.resolve(null, "a:b", 42))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
