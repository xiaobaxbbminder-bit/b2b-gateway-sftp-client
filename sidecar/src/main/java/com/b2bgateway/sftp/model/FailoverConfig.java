package com.b2bgateway.sftp.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public record FailoverConfig(
        int maxAttempts,
        long cooldownMs,
        long failbackAfterMs,
        long minDwellMs
) {
    public static final int DEFAULT_MAX_ATTEMPTS = 3;
    public static final long DEFAULT_COOLDOWN_MS = 30_000;
    public static final long DEFAULT_FAILBACK_AFTER_MS = 300_000;
    public static final long DEFAULT_MIN_DWELL_MS = 300_000;

    public int effectiveMaxAttempts() {
        return maxAttempts > 0 ? maxAttempts : DEFAULT_MAX_ATTEMPTS;
    }

    public long effectiveCooldownMs() {
        return cooldownMs > 0 ? cooldownMs : DEFAULT_COOLDOWN_MS;
    }

    public long effectiveFailbackAfterMs() {
        return failbackAfterMs > 0 ? failbackAfterMs : DEFAULT_FAILBACK_AFTER_MS;
    }

    public long effectiveMinDwellMs() {
        return minDwellMs > 0 ? minDwellMs : DEFAULT_MIN_DWELL_MS;
    }
}
