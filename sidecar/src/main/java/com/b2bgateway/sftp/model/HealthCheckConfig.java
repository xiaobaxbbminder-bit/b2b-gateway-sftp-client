package com.b2bgateway.sftp.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public record HealthCheckConfig(
        long intervalMs,
        long timeoutMs,
        String probePath,
        boolean writeProbe
) {
    public static final long DEFAULT_INTERVAL_MS = 30_000;
    public static final long DEFAULT_TIMEOUT_MS = 10_000;
    public static final String DEFAULT_PROBE_PATH = "/";

    public long effectiveIntervalMs() {
        return intervalMs > 0 ? intervalMs : DEFAULT_INTERVAL_MS;
    }

    public long effectiveTimeoutMs() {
        return timeoutMs > 0 ? timeoutMs : DEFAULT_TIMEOUT_MS;
    }

    public String effectiveProbePath() {
        return probePath == null || probePath.isBlank() ? DEFAULT_PROBE_PATH : probePath;
    }
}
