package com.b2bgateway.sftp.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public record EndpointGroupConfig(
        String id,
        String name,
        String strategy,
        HealthCheckConfig healthCheck,
        FailoverConfig failover,
        List<EndpointConfig> endpoints
) {
    public HealthCheckConfig effectiveHealthCheck() {
        return healthCheck == null
                ? new HealthCheckConfig(0, 0, null, false)
                : healthCheck;
    }

    public FailoverConfig effectiveFailover() {
        return failover == null
                ? new FailoverConfig(0, 0, 0, 0)
                : failover;
    }

    public List<EndpointConfig> effectiveEndpoints() {
        return endpoints == null ? List.of() : endpoints;
    }
}
