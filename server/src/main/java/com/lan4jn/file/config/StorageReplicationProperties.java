package com.lan4jn.file.config;

import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

@Component
@Validated
@ConfigurationProperties(prefix = "storage.replication")
public class StorageReplicationProperties {

    private boolean enabled = true;
    @Positive
    private long workerPollIntervalMs = 5000L;
    @Positive
    private int workerConcurrency = 4;
    @PositiveOrZero
    private long multipartThresholdBytes = 67_108_864L;
    @Positive
    private long multipartPartSizeBytes = 10_485_760L;
    @Positive
    private int circuitFailureThreshold = 3;
    @Positive
    private long circuitOpenDurationMs = 30_000L;
    @PositiveOrZero
    private long reconcileIntervalMs = 3_600_000L;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public long getWorkerPollIntervalMs() {
        return workerPollIntervalMs;
    }

    public void setWorkerPollIntervalMs(long workerPollIntervalMs) {
        this.workerPollIntervalMs = workerPollIntervalMs;
    }

    public int getWorkerConcurrency() {
        return workerConcurrency;
    }

    public void setWorkerConcurrency(int workerConcurrency) {
        this.workerConcurrency = workerConcurrency;
    }

    public long getMultipartThresholdBytes() {
        return multipartThresholdBytes;
    }

    public void setMultipartThresholdBytes(long multipartThresholdBytes) {
        this.multipartThresholdBytes = multipartThresholdBytes;
    }

    public long getMultipartPartSizeBytes() {
        return multipartPartSizeBytes;
    }

    public void setMultipartPartSizeBytes(long multipartPartSizeBytes) {
        this.multipartPartSizeBytes = multipartPartSizeBytes;
    }

    public int getCircuitFailureThreshold() {
        return circuitFailureThreshold;
    }

    public void setCircuitFailureThreshold(int circuitFailureThreshold) {
        this.circuitFailureThreshold = circuitFailureThreshold;
    }

    public long getCircuitOpenDurationMs() {
        return circuitOpenDurationMs;
    }

    public void setCircuitOpenDurationMs(long circuitOpenDurationMs) {
        this.circuitOpenDurationMs = circuitOpenDurationMs;
    }

    public long getReconcileIntervalMs() {
        return reconcileIntervalMs;
    }

    public void setReconcileIntervalMs(long reconcileIntervalMs) {
        this.reconcileIntervalMs = reconcileIntervalMs;
    }
}
