package com.lan4jn.file.storage.replication;

import com.lan4jn.file.config.StorageReplicationProperties;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageObjectNotFoundException;
import com.lan4jn.file.storage.StorageRequestException;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PrimaryCircuitBreakerTest {
    private final TestClock clock = new TestClock();
    private final PrimaryCircuitBreaker breaker = breaker(clock);

    @Test
    void healthyResponsesBreakFailureStreakAndOnlyOneHalfOpenProbeCanRun() {
        fail("first");
        assertThatThrownBy(() -> breaker.call("first", () -> {
            throw new StorageObjectNotFoundException("missing");
        })).isInstanceOf(StorageObjectNotFoundException.class);
        fail("first");
        assertThat(breaker.state("first")).isEqualTo(PrimaryCircuitBreaker.State.CLOSED);
        fail("first");
        assertThat(breaker.state("first")).isEqualTo(PrimaryCircuitBreaker.State.OPEN);
        assertThat(breaker.call("other", () -> "available")).isEqualTo("available");

        clock.now = Instant.ofEpochMilli(100);
        assertThat(breaker.state("first")).isEqualTo(PrimaryCircuitBreaker.State.HALF_OPEN);
        assertThat(breaker.call("first", () -> {
            assertThatThrownBy(() -> breaker.call("first", () -> "second probe"))
                    .isInstanceOf(PrimaryCircuitBreaker.CircuitOpenException.class);
            return "available again";
        })).isEqualTo("available again");
        assertThat(breaker.state("first")).isEqualTo(PrimaryCircuitBreaker.State.CLOSED);
    }

    @Test
    void invalidRequestsDoNotOpenBreakerOrConsumeHalfOpenProbe() {
        fail("source");
        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> breaker.call("source", () -> {
                throw new StorageRequestException("invalid range");
            })).isInstanceOf(StorageRequestException.class);
        }
        assertThat(breaker.state("source")).isEqualTo(PrimaryCircuitBreaker.State.CLOSED);
        fail("source");
        clock.now = Instant.ofEpochMilli(100);
        assertThatThrownBy(() -> breaker.call("source", () -> {
            throw new IllegalArgumentException("invalid key");
        })).isInstanceOf(IllegalArgumentException.class);
        assertThat(breaker.state("source")).isEqualTo(PrimaryCircuitBreaker.State.HALF_OPEN);
        assertThat(breaker.call("source", () -> 42)).isEqualTo(42);
    }

    @Test
    void lateSuccessCannotCloseANewerCircuitAndFailedProbeRenewsOpenPeriod() {
        assertThat(breaker.call("source", () -> {
            fail("source");
            fail("source");
            return "response from before trip";
        })).isEqualTo("response from before trip");
        assertThat(breaker.state("source")).isEqualTo(PrimaryCircuitBreaker.State.OPEN);
        clock.now = Instant.ofEpochMilli(100);
        fail("source");
        clock.now = Instant.ofEpochMilli(199);
        assertThat(breaker.state("source")).isEqualTo(PrimaryCircuitBreaker.State.OPEN);
        clock.now = Instant.ofEpochMilli(200);
        assertThat(breaker.call("source", () -> "second probe")).isEqualTo("second probe");
        assertThat(breaker.state("source")).isEqualTo(PrimaryCircuitBreaker.State.CLOSED);
    }

    private void fail(String source) {
        assertThatThrownBy(() -> breaker.call(source, () -> {
            throw new StorageException("network error");
        })).isInstanceOf(StorageException.class);
    }

    private static PrimaryCircuitBreaker breaker(Clock clock) {
        StorageReplicationProperties properties = new StorageReplicationProperties();
        properties.setCircuitFailureThreshold(2);
        properties.setCircuitOpenDurationMs(100);
        return new PrimaryCircuitBreaker(properties, clock);
    }

    private static final class TestClock extends Clock {
        private Instant now = Instant.EPOCH;

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(now, zone);
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
