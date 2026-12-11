package com.lan4jn.file.storage.replication;

import com.lan4jn.file.config.StorageReplicationProperties;
import com.lan4jn.file.storage.StorageException;
import com.lan4jn.file.storage.StorageMultipartUploadNotFoundException;
import com.lan4jn.file.storage.StorageObjectNotFoundException;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Supplier;

/** A failure streak and a single half-open probe, shared by all zones on the same datasource. */
@Component
@ConditionalOnProperty(prefix = "storage.routing", name = "enabled", havingValue = "true", matchIfMissing = true)
public class PrimaryCircuitBreaker {
    private static final Logger LOG = LogManager.getLogger(PrimaryCircuitBreaker.class);

    public enum State { CLOSED, OPEN, HALF_OPEN }

    private final ConcurrentMap<String, Circuit> circuits = new ConcurrentHashMap<>();
    private final StorageReplicationProperties properties;
    private final Clock clock;

    @Autowired
    public PrimaryCircuitBreaker(StorageReplicationProperties properties) {
        this(properties, Clock.systemUTC());
    }

    PrimaryCircuitBreaker(StorageReplicationProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    public State state(String datasourceId) {
        Circuit circuit = circuits.get(datasourceId);
        return circuit == null ? State.CLOSED : circuit.state();
    }

    public <T> T call(String datasourceId, Supplier<T> operation) {
        Circuit circuit = circuits.computeIfAbsent(datasourceId, Circuit::new);
        long generation = circuit.acquire();
        Outcome outcome = Outcome.IGNORED;
        try {
            T result = operation.get();
            outcome = Outcome.RESPONDED;
            return result;
        } catch (StorageObjectNotFoundException e) {
            // A business 404 is evidence that the primary responded correctly, including during a probe.
            outcome = Outcome.RESPONDED;
            throw e;
        } catch (RuntimeException e) {
            if (isInfrastructureFailure(e)) {
                outcome = Outcome.FAILED;
            }
            throw e;
        } finally {
            circuit.finish(generation, outcome);
        }
    }

    static boolean isInfrastructureFailure(RuntimeException failure) {
        return failure instanceof java.io.UncheckedIOException || (failure instanceof StorageException storage
                && !(storage instanceof StorageObjectNotFoundException
                || storage instanceof StorageMultipartUploadNotFoundException || storage.isRequestRejected()));
    }

    public static final class CircuitOpenException extends StorageException {
        private CircuitOpenException(String datasourceId) {
            super("主数据源正在熔断: " + datasourceId);
        }
    }

    private enum Outcome { RESPONDED, FAILED, IGNORED }

    private final class Circuit {
        private final String datasourceId;
        private State state = State.CLOSED;
        private long generation;
        private int failures;
        private long openUntil;
        private boolean probing;

        private Circuit(String datasourceId) {
            this.datasourceId = datasourceId;
        }

        private synchronized State state() {
            return state == State.OPEN && clock.millis() >= openUntil ? State.HALF_OPEN : state;
        }

        private synchronized long acquire() {
            state = state();
            if (state == State.OPEN || (state == State.HALF_OPEN && probing)) {
                throw new CircuitOpenException(datasourceId);
            }
            probing = state == State.HALF_OPEN;
            return generation;
        }

        private synchronized void finish(long attemptGeneration, Outcome outcome) {
            if (attemptGeneration != generation) {
                return; // Do not let a late response from a pre-trip attempt affect the new circuit.
            }
            if (state == State.HALF_OPEN) {
                probing = false;
            }
            if (outcome == Outcome.RESPONDED) {
                failures = 0;
                if (state == State.HALF_OPEN) {
                    state = State.CLOSED;
                    LOG.info("主数据源 {} 已恢复读访问", datasourceId);
                }
            } else if (outcome == Outcome.FAILED
                    && (state == State.HALF_OPEN || ++failures >= properties.getCircuitFailureThreshold())) {
                state = State.OPEN;
                openUntil = clock.millis() + properties.getCircuitOpenDurationMs();
                generation++;
                LOG.warn("主数据源 {} 已熔断，{} ms 后允许探测", datasourceId, properties.getCircuitOpenDurationMs());
            }
        }
    }
}
