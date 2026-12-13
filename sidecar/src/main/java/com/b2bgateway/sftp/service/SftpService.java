package com.b2bgateway.sftp.service;

import com.b2bgateway.sftp.model.EndpointConfig;
import com.b2bgateway.sftp.model.EndpointGroupConfig;
import com.b2bgateway.sftp.model.FailoverConfig;
import com.b2bgateway.sftp.model.HealthCheckConfig;
import com.b2bgateway.sftp.rpc.RpcServer;
import com.b2bgateway.sftp.sftp.ErrorKind;
import com.b2bgateway.sftp.sftp.FailoverException;
import com.b2bgateway.sftp.sftp.RemoteEntry;
import com.b2bgateway.sftp.sftp.SftpConnection;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClient.OpenMode;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

/**
 * 端点组、连接、健康检查、故障转移与文件传输的运行时服务。
 */
public final class SftpService implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(SftpService.class);
    private static final int HEALTH_FAILURE_THRESHOLD = 3;
    private static final int TRANSFER_BUFFER_SIZE = 64 * 1024;
    private static final long PROGRESS_INTERVAL_MS = 200;

    private final ObjectMapper mapper;
    private final EventSink events;
    private final ScheduledExecutorService scheduler;
    private final ExecutorService healthExecutor;
    private final Map<String, GroupRuntime> groups = new ConcurrentHashMap<>();
    private final Map<String, TransferTask> transfers = new ConcurrentHashMap<>();

    public SftpService(ObjectMapper mapper, EventSink events) {
        this.mapper = mapper;
        this.events = events;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(
                daemonFactory("health-scheduler")
        );
        this.healthExecutor = Executors.newFixedThreadPool(
                4,
                daemonFactory("health-check")
        );
    }

    // ------------------------------------------------------------------
    // 配置
    // ------------------------------------------------------------------

    public Map<String, Object> configure(JsonNode params) {
        JsonNode groupsNode = params == null ? null : params.get("groups");
        EndpointGroupConfig[] configs = new EndpointGroupConfig[0];

        if (groupsNode != null && !groupsNode.isNull()) {
            try {
                configs = mapper.treeToValue(groupsNode, EndpointGroupConfig[].class);
            } catch (JsonProcessingException error) {
                throw new RpcServer.RpcException(
                        RpcServer.INVALID_PARAMS,
                        "groups 配置无效：" + error.getOriginalMessage()
                );
            }
        }

        List<GroupRuntime> previous = new ArrayList<>(groups.values());
        groups.clear();
        for (GroupRuntime group : previous) {
            stopGroup(group);
        }

        for (EndpointGroupConfig config : configs) {
            if (config == null || isBlank(config.id())) continue;
            GroupRuntime group = new GroupRuntime(config);
            for (EndpointConfig endpoint : config.effectiveEndpoints()) {
                if (endpoint == null || isBlank(endpoint.id())) continue;
                group.endpoints.put(endpoint.id(), new EndpointRuntime(endpoint));
            }
            groups.put(config.id(), group);
            scheduleHealthCheck(group);
        }

        events.emit("groups.configured", mapOf("groupCount", groups.size()));
        return mapOf("groupCount", groups.size());
    }

    // ------------------------------------------------------------------
    // 连接
    // ------------------------------------------------------------------

    public Map<String, Object> open(JsonNode params) {
        String groupId = requiredText(params, "groupId");
        String preferred = optionalText(params, "endpointId");
        GroupRuntime group = requireGroup(groupId);

        group.lock.lock();
        try {
            String previous = group.activeEndpointId;
            closeConnection(group);
            group.preferredEndpointId = preferred;
            Map<String, Object> result = connectLocked(group, preferred, previous, "manual");
            return result;
        } finally {
            group.lock.unlock();
        }
    }

    public Map<String, Object> close(JsonNode params) {
        String groupId = requiredText(params, "groupId");
        GroupRuntime group = requireGroup(groupId);

        group.lock.lock();
        try {
            String previous = group.activeEndpointId;
            closeConnection(group);
            events.emit("connection.closed", mapOf(
                    "groupId", groupId,
                    "endpointId", previous
            ));
            return connectionStatus(group);
        } finally {
            group.lock.unlock();
        }
    }

    public Map<String, Object> status(JsonNode params) {
        String groupId = requiredText(params, "groupId");
        GroupRuntime group = groups.get(groupId);
        if (group == null) {
            return mapOf(
                    "groupId", groupId,
                    "activeEndpointId", null,
                    "preferredEndpointId", null,
                    "connected", false,
                    "connectedAt", null,
                    "endpoints", List.of()
            );
        }
        return connectionStatus(group);
    }

    private Map<String, Object> connectionStatus(GroupRuntime group) {
        List<Map<String, Object>> endpoints = group.endpoints.values().stream()
                .sorted(Comparator.comparingInt(runtime -> priority(runtime.config)))
                .map(runtime -> mapOf(
                        "endpointId", runtime.config.id(),
                        "label", runtime.config.label(),
                        "host", runtime.config.host(),
                        "port", runtime.config.port() > 0 ? runtime.config.port() : 22,
                        "priority", priority(runtime.config),
                        "enabled", enabled(runtime.config),
                        "state", runtime.state,
                        "lastError", runtime.lastError,
                        "lastCheckedAt", iso(runtime.lastCheckedAt),
                        "latencyMs", runtime.latencyMs
                ))
                .collect(Collectors.toList());

        return mapOf(
                "groupId", group.config.id(),
                "activeEndpointId", group.activeEndpointId,
                "preferredEndpointId", group.preferredEndpointId,
                "connected", group.connection != null && group.connection.isOpen(),
                "connectedAt", iso(group.connectedAt),
                "endpoints", endpoints
        );
    }

    private Map<String, Object> connectLocked(
            GroupRuntime group,
            String preferredEndpointId,
            String previousEndpointId,
            String reason
    ) {
        List<EndpointRuntime> candidates = group.endpoints.values().stream()
                .filter(runtime -> enabled(runtime.config))
                .sorted(Comparator.comparingInt(runtime -> priority(runtime.config)))
                .collect(Collectors.toCollection(ArrayList::new));

        if (candidates.isEmpty()) {
            throw new RpcServer.RpcException(
                    RpcServer.INVALID_PARAMS,
                    "端点组 " + group.config.id() + " 没有启用的端点"
            );
        }

        if (preferredEndpointId != null) {
            candidates.sort(Comparator.comparing(
                    runtime -> runtime.config.id().equals(preferredEndpointId) ? 0 : 1
            ));
        }

        FailoverConfig failover = group.config.effectiveFailover();
        HealthCheckConfig health = group.config.effectiveHealthCheck();
        int maxAttempts = Math.min(
                Math.max(1, failover.effectiveMaxAttempts()),
                candidates.size()
        );

        String lastError = null;
        ErrorKind lastKind = ErrorKind.UNKNOWN;
        int attempted = 0;
        boolean attemptedIgnoringCooldown = false;
        long now = System.currentTimeMillis();

        for (EndpointRuntime endpoint : candidates) {
            if (attempted >= maxAttempts) break;

            boolean preferred = endpoint.config.id().equals(preferredEndpointId);
            if (!preferred && now < endpoint.cooldownUntil) {
                continue;
            }

            attempted++;
            if (attempted == 1 && now < endpoint.cooldownUntil) {
                attemptedIgnoringCooldown = true;
            }

            endpoint.state = "PROBING";
            endpoint.lastError = null;
            emitEndpoint(group, endpoint);

            long started = System.nanoTime();
            try {
                SftpConnection connection = SftpConnection.connect(
                        endpoint.config,
                        health.effectiveTimeoutMs(),
                        fingerprint -> emitHostKey(group, endpoint, fingerprint)
                );
                long latency = elapsedMs(started);

                group.connection = connection;
                group.activeEndpointId = endpoint.config.id();
                group.connectedAt = System.currentTimeMillis();
                group.failoverInProgress = false;

                endpoint.state = "HEALTHY";
                endpoint.consecutiveFailures = 0;
                endpoint.cooldownUntil = 0;
                endpoint.healthySince = group.connectedAt;
                endpoint.lastError = null;
                endpoint.lastErrorKind = null;
                endpoint.lastCheckedAt = group.connectedAt;
                endpoint.latencyMs = latency;
                emitEndpoint(group, endpoint);

                boolean switched = previousEndpointId != null
                        && !previousEndpointId.equals(endpoint.config.id());
                boolean initialFallback = attempted > 1;

                emitConnectionState(group, "connected", endpoint.config.id(), null);
                events.emit("connection.opened", mapOf(
                        "groupId", group.config.id(),
                        "endpointId", endpoint.config.id(),
                        "host", endpoint.config.host(),
                        "port", endpoint.config.port() > 0 ? endpoint.config.port() : 22,
                        "latencyMs", latency
                ));

                if (switched || initialFallback) {
                    events.emit("failover.occurred", mapOf(
                            "groupId", group.config.id(),
                            "from", previousEndpointId,
                            "to", endpoint.config.id(),
                            "reason", reason,
                            "latencyMs", latency
                    ));
                }

                return mapOf(
                        "groupId", group.config.id(),
                        "endpointId", endpoint.config.id(),
                        "label", endpoint.config.label(),
                        "host", endpoint.config.host(),
                        "port", endpoint.config.port() > 0 ? endpoint.config.port() : 22,
                        "username", endpoint.config.username(),
                        "connectedAt", iso(group.connectedAt),
                        "latencyMs", latency,
                        "failover", switched || initialFallback
                );
            } catch (FailoverException error) {
                long latency = elapsedMs(started);
                endpoint.consecutiveFailures++;
                endpoint.lastError = error.getMessage();
                endpoint.lastErrorKind = error.kind();
                endpoint.lastCheckedAt = System.currentTimeMillis();
                endpoint.latencyMs = latency;
                endpoint.state = error.kind().failoverEligible() ? "COOLDOWN" : "UNHEALTHY";
                if (error.kind().failoverEligible()) {
                    endpoint.cooldownUntil = System.currentTimeMillis()
                            + failover.effectiveCooldownMs();
                }
                emitEndpoint(group, endpoint);

                lastError = error.getMessage();
                lastKind = error.kind();

                if (!error.kind().failoverEligible()) {
                    emitConnectionState(group, "error", null, error.getMessage());
                    throw new RpcServer.RpcException(
                            RpcServer.INTERNAL_ERROR,
                            error.getMessage()
                    );
                }
            }
        }

        String message = lastError == null
                ? "所有端点均不可用"
                : "所有端点均不可用，最后一次错误：" + lastError;
        emitConnectionState(group, "error", null, message);
        throw new RpcServer.RpcException(
                RpcServer.INTERNAL_ERROR,
                message + (attemptedIgnoringCooldown ? "（已忽略冷却）" : "")
        );
    }

    private void closeConnection(GroupRuntime group) {
        SftpConnection connection = group.connection;
        group.connection = null;
        group.activeEndpointId = null;
        if (connection != null) {
            connection.close();
        }
    }

    // ------------------------------------------------------------------
    // 健康检查
    // ------------------------------------------------------------------

    private void scheduleHealthCheck(GroupRuntime group) {
        if (group.endpoints.isEmpty()) return;
        long interval = group.config.effectiveHealthCheck().effectiveIntervalMs();
        group.healthTask = scheduler.scheduleWithFixedDelay(() -> {
            try {
                checkGroup(group, true);
            } catch (Throwable error) {
                log.warn("健康检查失败 group={}", group.config.id(), error);
            }
        }, 2_000, interval, TimeUnit.MILLISECONDS);
    }

    public Map<String, Object> healthCheck(JsonNode params) {
        String groupId = optionalText(params, "groupId");
        List<Map<String, Object>> results = new ArrayList<>();

        if (groupId != null) {
            GroupRuntime group = requireGroup(groupId);
            checkGroup(group, true);
            results.add(healthSummary(group));
        } else {
            for (GroupRuntime group : groups.values()) {
                checkGroup(group, true);
                results.add(healthSummary(group));
            }
        }

        return mapOf("groups", results);
    }

    private void checkGroup(GroupRuntime group, boolean autoFailover) {
        List<EndpointRuntime> endpoints = new ArrayList<>(group.endpoints.values());
        if (endpoints.isEmpty()) return;

        HealthCheckConfig config = group.config.effectiveHealthCheck();
        List<CompletableFuture<HealthResult>> futures = endpoints.stream()
                .map(endpoint -> CompletableFuture.supplyAsync(
                        () -> checkEndpoint(endpoint.config, config),
                        healthExecutor
                ))
                .collect(Collectors.toList());

        List<Map<String, Object>> summaries = new ArrayList<>();
        for (int index = 0; index < endpoints.size(); index++) {
            EndpointRuntime endpoint = endpoints.get(index);
            HealthResult result;
            try {
                result = futures.get(index).join();
            } catch (Exception error) {
                result = HealthResult.failed(
                        endpoint.config.id(),
                        ErrorKind.UNKNOWN,
                        safeMessage(error),
                        0,
                        null
                );
            }

            group.lock.lock();
            try {
                applyHealthResult(group, endpoint, result);
            } finally {
                group.lock.unlock();
            }
            emitEndpoint(group, endpoint);
            summaries.add(result.toMap());
        }

        events.emit("health.checked", mapOf(
                "groupId", group.config.id(),
                "results", summaries
        ));

        if (!autoFailover) return;

        EndpointRuntime active = group.activeEndpointId == null
                ? null
                : group.endpoints.get(group.activeEndpointId);

        if (active != null
                && "UNHEALTHY".equals(active.state)
                && active.consecutiveFailures >= HEALTH_FAILURE_THRESHOLD
                && active.lastErrorKind != null
                && active.lastErrorKind.failoverEligible()) {
            triggerFailover(group, active.config.id(), "health_check");
        } else {
            maybeFailback(group);
        }
    }

    private HealthResult checkEndpoint(EndpointConfig endpoint, HealthCheckConfig config) {
        long started = System.nanoTime();
        try (SftpConnection connection = SftpConnection.connect(
                endpoint,
                config.effectiveTimeoutMs(),
                fingerprint -> {
                }
        )) {
            connection.sftp().stat(config.effectiveProbePath());

            if (config.writeProbe()) {
                String probePath = joinPath(
                        config.effectiveProbePath(),
                        ".b2b-health-" + UUID.randomUUID()
                );
                try (OutputStream output = connection.sftp().write(
                        probePath,
                        OpenMode.Write,
                        OpenMode.Create,
                        OpenMode.Truncate
                )) {
                    output.write('x');
                }
                connection.sftp().remove(probePath);
            }

            return HealthResult.ok(
                    endpoint.id(),
                    elapsedMs(started),
                    connection.observedFingerprint()
            );
        } catch (FailoverException error) {
            return HealthResult.failed(
                    endpoint.id(),
                    error.kind(),
                    error.getMessage(),
                    elapsedMs(started),
                    null
            );
        } catch (Exception error) {
            return HealthResult.failed(
                    endpoint.id(),
                    ErrorClassifierHelper.classify(error),
                    safeMessage(error),
                    elapsedMs(started),
                    null
            );
        }
    }

    private void applyHealthResult(
            GroupRuntime group,
            EndpointRuntime endpoint,
            HealthResult result
    ) {
        long now = System.currentTimeMillis();
        endpoint.lastCheckedAt = now;
        endpoint.latencyMs = result.latencyMs;

        if (result.ok) {
            if (!"HEALTHY".equals(endpoint.state)) {
                endpoint.healthySince = now;
            }
            endpoint.state = "HEALTHY";
            endpoint.consecutiveFailures = 0;
            endpoint.cooldownUntil = 0;
            endpoint.lastError = null;
            endpoint.lastErrorKind = null;
        } else {
            endpoint.consecutiveFailures++;
            endpoint.lastError = result.error;
            endpoint.lastErrorKind = result.kind;
            if (result.kind != null && result.kind.failoverEligible()) {
                endpoint.state = endpoint.consecutiveFailures >= HEALTH_FAILURE_THRESHOLD
                        ? "UNHEALTHY"
                        : "COOLDOWN";
                endpoint.cooldownUntil = now
                        + group.config.effectiveFailover().effectiveCooldownMs();
            } else {
                endpoint.state = "UNHEALTHY";
            }
        }
    }

    private void triggerFailover(GroupRuntime group, String failedEndpointId, String reason) {
        group.lock.lock();
        try {
            if (!failedEndpointId.equals(group.activeEndpointId)) return;

            String previous = group.activeEndpointId;
            log.warn("端点 {} 连续健康检查失败，触发故障转移", previous);
            closeConnection(group);
            emitConnectionState(group, "failing_over", previous, null);
            events.emit("failover.triggered", mapOf(
                    "groupId", group.config.id(),
                    "from", previous,
                    "reason", reason
            ));

            try {
                connectLocked(group, null, previous, reason);
            } catch (RuntimeException error) {
                log.warn("故障转移失败 group={}", group.config.id(), error);
                emitConnectionState(group, "error", null, error.getMessage());
            }
        } finally {
            group.lock.unlock();
        }
    }

    private void maybeFailback(GroupRuntime group) {
        group.lock.lock();
        try {
            if (group.activeEndpointId == null || group.preferredEndpointId != null) return;

            FailoverConfig failover = group.config.effectiveFailover();
            long now = System.currentTimeMillis();
            if (now - group.connectedAt < failover.effectiveMinDwellMs()) return;

            EndpointRuntime active = group.endpoints.get(group.activeEndpointId);
            if (active == null) return;

            EndpointRuntime best = group.endpoints.values().stream()
                    .filter(runtime -> enabled(runtime.config))
                    .filter(runtime -> !runtime.config.id().equals(active.config.id()))
                    .filter(runtime -> "HEALTHY".equals(runtime.state))
                    .filter(runtime -> runtime.healthySince > 0
                            && now - runtime.healthySince >= failover.effectiveFailbackAfterMs())
                    .filter(runtime -> priority(runtime.config) < priority(active.config))
                    .min(Comparator.comparingInt(runtime -> priority(runtime.config)))
                    .orElse(null);

            if (best == null) return;

            String previous = group.activeEndpointId;
            closeConnection(group);
            try {
                connectLocked(group, best.config.id(), previous, "failback");
            } catch (RuntimeException error) {
                log.warn("自动切回失败 group={}", group.config.id(), error);
            }
        } finally {
            group.lock.unlock();
        }
    }

    // ------------------------------------------------------------------
    // SFTP 操作
    // ------------------------------------------------------------------

    public Map<String, Object> list(JsonNode params) {
        String groupId = requiredText(params, "groupId");
        String path = optionalText(params, "path");
        String target = path == null || path.isBlank() ? "/" : path;

        return withSftp(groupId, (sftp, group) -> {
            List<RemoteEntry> entries = new ArrayList<>();
            for (SftpClient.DirEntry entry : sftp.readDir(target)) {
                String name = entry.getFilename();
                if (name == null || ".".equals(name) || "..".equals(name)) continue;

                SftpClient.Attributes attributes = entry.getAttributes();
                entries.add(RemoteEntry.from(
                        target,
                        name,
                        attributes.isDirectory(),
                        attributes.isSymbolicLink(),
                        attributes.getSize(),
                        attributes.getModifyTime() == null
                                ? null
                                : attributes.getModifyTime().toInstant(),
                        attributes.getPermissions()
                ));
            }

            entries.sort(Comparator
                    .comparing((RemoteEntry entry) -> !"directory".equals(entry.type()))
                    .thenComparing(RemoteEntry::name, String.CASE_INSENSITIVE_ORDER));

            return mapOf(
                    "groupId", groupId,
                    "path", target,
                    "entries", entries
            );
        }, true);
    }

    public Map<String, Object> exists(JsonNode params) {
        String groupId = requiredText(params, "groupId");
        String path = requiredText(params, "path");

        return withSftp(groupId, (sftp, group) -> {
            try {
                SftpClient.Attributes attributes = sftp.stat(path);
                return mapOf(
                        "exists", true,
                        "type", attributes.isDirectory()
                                ? "directory"
                                : attributes.isSymbolicLink() ? "symlink" : "file",
                        "size", attributes.getSize()
                );
            } catch (SftpException error) {
                if (error.getStatus() == SftpConstants.SSH_FX_NO_SUCH_FILE) {
                    return mapOf("exists", false, "type", null, "size", 0);
                }
                throw error;
            }
        }, true);
    }

    public Map<String, Object> stat(JsonNode params) {
        String groupId = requiredText(params, "groupId");
        String path = requiredText(params, "path");

        return withSftp(groupId, (sftp, group) -> {
            SftpClient.Attributes attributes = sftp.stat(path);
            String name = path;
            int slash = path.lastIndexOf('/');
            if (slash >= 0 && slash < path.length() - 1) {
                name = path.substring(slash + 1);
            }
            RemoteEntry entry = RemoteEntry.from(
                    parentPath(path),
                    name,
                    attributes.isDirectory(),
                    attributes.isSymbolicLink(),
                    attributes.getSize(),
                    attributes.getModifyTime() == null
                            ? null
                            : attributes.getModifyTime().toInstant(),
                    attributes.getPermissions()
            );
            return mapOf("groupId", groupId, "entry", entry);
        }, true);
    }

    public Map<String, Object> mkdir(JsonNode params) {
        String groupId = requiredText(params, "groupId");
        String path = requiredText(params, "path");

        return withSftp(groupId, (sftp, group) -> {
            sftp.mkdir(path);
            return mapOf("groupId", groupId, "path", path, "ok", true);
        }, false);
    }

    public Map<String, Object> remove(JsonNode params) {
        String groupId = requiredText(params, "groupId");
        String path = requiredText(params, "path");

        return withSftp(groupId, (sftp, group) -> {
            try {
                sftp.remove(path);
            } catch (IOException error) {
                sftp.rmdir(path);
            }
            return mapOf("groupId", groupId, "path", path, "ok", true);
        }, false);
    }

    public Map<String, Object> rename(JsonNode params) {
        String groupId = requiredText(params, "groupId");
        String from = requiredText(params, "from");
        String to = requiredText(params, "to");

        return withSftp(groupId, (sftp, group) -> {
            sftp.rename(from, to, SftpClient.CopyMode.Overwrite);
            return mapOf("groupId", groupId, "from", from, "to", to, "ok", true);
        }, false);
    }

    public Map<String, Object> hostKeyProbe(JsonNode params) {
        String groupId = requiredText(params, "groupId");
        String endpointId = requiredText(params, "endpointId");
        GroupRuntime group = requireGroup(groupId);
        EndpointRuntime runtime = group.endpoints.get(endpointId);
        if (runtime == null) {
            throw new RpcServer.RpcException(
                    RpcServer.INVALID_PARAMS,
                    "未知端点：" + endpointId
            );
        }

        EndpointConfig endpoint = runtime.config;
        EndpointConfig probeConfig = new EndpointConfig(
                endpoint.id(),
                endpoint.label(),
                endpoint.host(),
                endpoint.port(),
                endpoint.username(),
                endpoint.authType(),
                endpoint.password(),
                endpoint.privateKey(),
                endpoint.privateKeyPassphrase(),
                "",
                endpoint.priority(),
                endpoint.enabled()
        );

        AtomicReference<String> fingerprint = new AtomicReference<>();
        try (SftpConnection connection = SftpConnection.connect(
                probeConfig,
                group.config.effectiveHealthCheck().effectiveTimeoutMs(),
                fingerprint::set
        )) {
            String observed = fingerprint.get() != null
                    ? fingerprint.get()
                    : connection.observedFingerprint();
            return mapOf(
                    "groupId", groupId,
                    "endpointId", endpointId,
                    "fingerprint", observed
            );
        } catch (FailoverException error) {
            throw new RpcServer.RpcException(
                    RpcServer.INTERNAL_ERROR,
                    error.getMessage()
            );
        }
    }

    // ------------------------------------------------------------------
    // 传输
    // ------------------------------------------------------------------

    public Map<String, Object> download(JsonNode params) {
        String groupId = requiredText(params, "groupId");
        String remotePath = requiredText(params, "remotePath");
        String localPath = requiredText(params, "localPath");
        String transferId = optionalText(params, "transferId");
        if (transferId == null) transferId = "t-" + UUID.randomUUID();

        TransferTask task = new TransferTask(
                transferId,
                groupId,
                "download",
                remotePath,
                localPath
        );
        transfers.put(transferId, task);

        GroupRuntime group = requireGroup(groupId);
        group.lock.lock();
        try {
            ensureConnection(group);
            try {
                return downloadAttempt(group, task);
            } catch (Exception firstError) {
                FailoverException error = asFailover(firstError, group.activeEndpointId);
                markOperationFailure(group, group.activeEndpointId, error);
                if (!error.kind().failoverEligible()) {
                    emitTransferFailed(task, error.getMessage());
                    throw new RpcServer.RpcException(RpcServer.INTERNAL_ERROR, error.getMessage());
                }

                closeConnection(group);
                emitConnectionState(group, "lost", null, error.getMessage());
                ensureConnection(group);
                try {
                    return downloadAttempt(group, task);
                } catch (Exception secondError) {
                    FailoverException retryError = asFailover(secondError, group.activeEndpointId);
                    emitTransferFailed(task, retryError.getMessage());
                    throw new RpcServer.RpcException(
                            RpcServer.INTERNAL_ERROR,
                            retryError.getMessage()
                    );
                }
            }
        } finally {
            group.lock.unlock();
            transfers.remove(transferId);
        }
    }

    private Map<String, Object> downloadAttempt(GroupRuntime group, TransferTask task)
            throws Exception {
        SftpClient sftp = group.connection.sftp();
        SftpClient.Attributes attributes = sftp.stat(task.remotePath);
        long total = attributes.getSize();
        String modifiedAt = attributes.getModifyTime() == null
                ? null
                : attributes.getModifyTime().toInstant().toString();

        Path target = Path.of(task.localPath);
        if (target.getParent() != null) {
            Files.createDirectories(target.getParent());
        }
        Path temp = Path.of(task.localPath + ".part");
        Path metaPath = Path.of(task.localPath + ".part.meta");

        long offset = 0;
        DownloadMeta meta = readMeta(metaPath);
        boolean resume = meta != null
                && task.remotePath.equals(meta.remotePath)
                && total == meta.size
                && equalsNullable(modifiedAt, meta.modifiedAt)
                && Files.exists(temp)
                && Files.size(temp) <= total;

        if (resume) {
            offset = Files.size(temp);
        } else {
            Files.deleteIfExists(temp);
            Files.deleteIfExists(metaPath);
        }

        if (offset >= total) {
            Files.deleteIfExists(temp);
            offset = 0;
        }

        writeMeta(metaPath, new DownloadMeta(task.remotePath, total, modifiedAt));
        task.total = total;
        task.bytes = offset;

        try (InputStream input = sftp.read(task.remotePath, OpenMode.Read);
             OutputStream output = Files.newOutputStream(
                     temp,
                     StandardOpenOption.CREATE,
                     StandardOpenOption.APPEND
             )) {
            if (offset > 0) {
                input.skipNBytes(offset);
            }

            byte[] buffer = new byte[TRANSFER_BUFFER_SIZE];
            long lastProgress = 0;
            int read;
            while ((read = input.read(buffer)) != -1) {
                if (task.cancelled.get()) {
                    throw new FailoverException(
                            ErrorKind.CANCELLED,
                            group.activeEndpointId,
                            "下载已取消"
                    );
                }
                output.write(buffer, 0, read);
                task.bytes += read;

                long now = System.currentTimeMillis();
                if (now - lastProgress >= PROGRESS_INTERVAL_MS || task.bytes >= total) {
                    emitProgress(task);
                    lastProgress = now;
                }
            }
        }

        if (task.bytes != total) {
            throw new IOException(
                    "下载大小不一致，期望 " + total + " 字节，实际 " + task.bytes + " 字节"
            );
        }

        moveReplacing(temp, target);
        Files.deleteIfExists(metaPath);
        emitTransferCompleted(task);
        return mapOf(
                "transferId", task.id,
                "direction", task.direction,
                "remotePath", task.remotePath,
                "localPath", task.localPath,
                "bytes", task.bytes,
                "total", task.total,
                "status", "completed"
        );
    }

    public Map<String, Object> upload(JsonNode params) {
        String groupId = requiredText(params, "groupId");
        String localPath = requiredText(params, "localPath");
        String remotePath = requiredText(params, "remotePath");
        String transferId = optionalText(params, "transferId");
        if (transferId == null) transferId = "t-" + UUID.randomUUID();

        Path source = Path.of(localPath);
        if (!Files.isRegularFile(source)) {
            throw new RpcServer.RpcException(
                    RpcServer.INVALID_PARAMS,
                    "本地文件不存在：" + localPath
            );
        }

        TransferTask task = new TransferTask(
                transferId,
                groupId,
                "upload",
                remotePath,
                localPath
        );
        transfers.put(transferId, task);

        GroupRuntime group = requireGroup(groupId);
        group.lock.lock();
        try {
            ensureConnection(group);
            try {
                return uploadAttempt(group, task, source);
            } catch (Exception firstError) {
                FailoverException error = asFailover(firstError, group.activeEndpointId);
                markOperationFailure(group, group.activeEndpointId, error);
                if (!error.kind().failoverEligible()) {
                    emitTransferFailed(task, error.getMessage());
                    throw new RpcServer.RpcException(RpcServer.INTERNAL_ERROR, error.getMessage());
                }

                closeConnection(group);
                emitConnectionState(group, "lost", null, error.getMessage());
                ensureConnection(group);
                try {
                    return uploadAttempt(group, task, source);
                } catch (Exception secondError) {
                    FailoverException retryError = asFailover(secondError, group.activeEndpointId);
                    emitTransferFailed(task, retryError.getMessage());
                    throw new RpcServer.RpcException(
                            RpcServer.INTERNAL_ERROR,
                            retryError.getMessage()
                    );
                }
            }
        } finally {
            group.lock.unlock();
            transfers.remove(transferId);
        }
    }

    private Map<String, Object> uploadAttempt(
            GroupRuntime group,
            TransferTask task,
            Path source
    ) throws Exception {
        SftpClient sftp = group.connection.sftp();
        long total = Files.size(source);
        String tempRemote = tempRemotePath(task.remotePath, task.id);

        task.total = total;
        task.bytes = 0;

        try (InputStream input = Files.newInputStream(source);
             OutputStream output = sftp.write(
                     tempRemote,
                     OpenMode.Write,
                     OpenMode.Create,
                     OpenMode.Truncate
             )) {
            byte[] buffer = new byte[TRANSFER_BUFFER_SIZE];
            long lastProgress = 0;
            int read;
            while ((read = input.read(buffer)) != -1) {
                if (task.cancelled.get()) {
                    throw new FailoverException(
                            ErrorKind.CANCELLED,
                            group.activeEndpointId,
                            "上传已取消"
                    );
                }
                output.write(buffer, 0, read);
                task.bytes += read;

                long now = System.currentTimeMillis();
                if (now - lastProgress >= PROGRESS_INTERVAL_MS || task.bytes >= total) {
                    emitProgress(task);
                    lastProgress = now;
                }
            }
        }

        long uploaded = sftp.stat(tempRemote).getSize();
        if (uploaded != total) {
            throw new IOException(
                    "上传大小不一致，期望 " + total + " 字节，远端为 " + uploaded + " 字节"
            );
        }

        try {
            sftp.rename(tempRemote, task.remotePath, SftpClient.CopyMode.Overwrite);
        } catch (IOException error) {
            try {
                sftp.rename(tempRemote, task.remotePath);
            } catch (IOException ignored) {
                try {
                    sftp.remove(tempRemote);
                } catch (IOException ignoredCleanup) {
                    // 保留临时文件，便于排查
                }
                throw error;
            }
        }

        emitTransferCompleted(task);
        return mapOf(
                "transferId", task.id,
                "direction", task.direction,
                "remotePath", task.remotePath,
                "localPath", task.localPath,
                "bytes", task.bytes,
                "total", task.total,
                "status", "completed"
        );
    }

    public Map<String, Object> cancelTransfer(JsonNode params) {
        String transferId = requiredText(params, "transferId");
        TransferTask task = transfers.get(transferId);
        if (task == null) {
            return mapOf("transferId", transferId, "cancelled", false);
        }
        task.cancelled.set(true);
        return mapOf("transferId", transferId, "cancelled", true);
    }

    // ------------------------------------------------------------------
    // 通用操作
    // ------------------------------------------------------------------

    private <T> T withSftp(
            String groupId,
            SftpOperation<T> operation,
            boolean retryOnFailure
    ) {
        GroupRuntime group = requireGroup(groupId);
        group.lock.lock();
        try {
            ensureConnection(group);

            for (int attempt = 0; ; attempt++) {
                String active = group.activeEndpointId;
                try {
                    return operation.run(group.connection.sftp(), group);
                } catch (Exception error) {
                    FailoverException failover = asFailover(error, active);
                    markOperationFailure(group, active, failover);

                    if (!failover.kind().failoverEligible() || !retryOnFailure || attempt >= 1) {
                        throw new RpcServer.RpcException(
                                RpcServer.INTERNAL_ERROR,
                                failover.getMessage()
                        );
                    }

                    closeConnection(group);
                    emitConnectionState(group, "lost", null, failover.getMessage());
                    ensureConnection(group);
                }
            }
        } finally {
            group.lock.unlock();
        }
    }

    private void ensureConnection(GroupRuntime group) {
        if (group.connection != null && group.connection.isOpen()) {
            return;
        }
        connectLocked(
                group,
                group.preferredEndpointId,
                group.activeEndpointId,
                "reconnect"
        );
    }

    private void markOperationFailure(
            GroupRuntime group,
            String endpointId,
            FailoverException error
    ) {
        if (endpointId == null) return;
        EndpointRuntime endpoint = group.endpoints.get(endpointId);
        if (endpoint == null) return;

        EndpointRuntime runtime = endpoint;
        runtime.consecutiveFailures++;
        runtime.lastError = error.getMessage();
        runtime.lastErrorKind = error.kind();
        runtime.lastCheckedAt = System.currentTimeMillis();
        runtime.state = error.kind().failoverEligible() ? "COOLDOWN" : "UNHEALTHY";
        if (error.kind().failoverEligible()) {
            runtime.cooldownUntil = System.currentTimeMillis()
                    + group.config.effectiveFailover().effectiveCooldownMs();
        }
        emitEndpoint(group, runtime);
    }

    private FailoverException asFailover(Throwable error, String endpointId) {
        if (error instanceof FailoverException failover) {
            return failover;
        }
        ErrorKind kind = ErrorClassifierHelper.classify(error);
        return new FailoverException(
                kind,
                endpointId,
                safeMessage(error),
                error
        );
    }

    private GroupRuntime requireGroup(String groupId) {
        GroupRuntime group = groups.get(groupId);
        if (group == null) {
            throw new RpcServer.RpcException(
                    RpcServer.INVALID_PARAMS,
                    "未知端点组：" + groupId
            );
        }
        return group;
    }

    private void stopGroup(GroupRuntime group) {
        if (group.healthTask != null) {
            group.healthTask.cancel(false);
            group.healthTask = null;
        }
        group.lock.lock();
        try {
            closeConnection(group);
        } finally {
            group.lock.unlock();
        }
    }

    // ------------------------------------------------------------------
    // 事件与工具
    // ------------------------------------------------------------------

    private void emitEndpoint(GroupRuntime group, EndpointRuntime endpoint) {
        events.emit("endpoint.state", mapOf(
                "groupId", group.config.id(),
                "endpointId", endpoint.config.id(),
                "label", endpoint.config.label(),
                "state", endpoint.state,
                "lastError", endpoint.lastError,
                "lastErrorKind", endpoint.lastErrorKind == null
                        ? null
                        : endpoint.lastErrorKind.name(),
                "lastCheckedAt", iso(endpoint.lastCheckedAt),
                "latencyMs", endpoint.latencyMs,
                "consecutiveFailures", endpoint.consecutiveFailures
        ));
    }

    private void emitConnectionState(
            GroupRuntime group,
            String state,
            String endpointId,
            String error
    ) {
        events.emit("connection.state", mapOf(
                "groupId", group.config.id(),
                "state", state,
                "endpointId", endpointId,
                "error", error,
                "connectedAt", iso(group.connectedAt)
        ));
    }

    private void emitHostKey(
            GroupRuntime group,
            EndpointRuntime endpoint,
            String fingerprint
    ) {
        boolean trusted = endpoint.config.hostKeyFingerprint() != null
                && !endpoint.config.hostKeyFingerprint().isBlank();
        events.emit("hostkey.observed", mapOf(
                "groupId", group.config.id(),
                "endpointId", endpoint.config.id(),
                "fingerprint", fingerprint,
                "trusted", trusted
        ));
    }

    private void emitProgress(TransferTask task) {
        events.emit("transfer.progress", mapOf(
                "transferId", task.id,
                "groupId", task.groupId,
                "direction", task.direction,
                "remotePath", task.remotePath,
                "localPath", task.localPath,
                "bytes", task.bytes,
                "total", task.total
        ));
    }

    private void emitTransferCompleted(TransferTask task) {
        events.emit("transfer.completed", mapOf(
                "transferId", task.id,
                "groupId", task.groupId,
                "direction", task.direction,
                "remotePath", task.remotePath,
                "localPath", task.localPath,
                "bytes", task.bytes,
                "total", task.total
        ));
    }

    private void emitTransferFailed(TransferTask task, String error) {
        events.emit("transfer.failed", mapOf(
                "transferId", task.id,
                "groupId", task.groupId,
                "direction", task.direction,
                "remotePath", task.remotePath,
                "localPath", task.localPath,
                "bytes", task.bytes,
                "total", task.total,
                "error", error
        ));
    }

    private Map<String, Object> healthSummary(GroupRuntime group) {
        List<Map<String, Object>> endpoints = group.endpoints.values().stream()
                .map(runtime -> mapOf(
                        "endpointId", runtime.config.id(),
                        "state", runtime.state,
                        "lastError", runtime.lastError,
                        "latencyMs", runtime.latencyMs,
                        "lastCheckedAt", iso(runtime.lastCheckedAt)
                ))
                .collect(Collectors.toList());
        return mapOf("groupId", group.config.id(), "endpoints", endpoints);
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
        healthExecutor.shutdownNow();
        for (GroupRuntime group : groups.values()) {
            stopGroup(group);
        }
        groups.clear();
        transfers.clear();
    }

    private static String requiredText(JsonNode params, String field) {
        String value = optionalText(params, field);
        if (value == null) {
            throw new RpcServer.RpcException(
                    RpcServer.INVALID_PARAMS,
                    "缺少必填参数：" + field
            );
        }
        return value;
    }

    private static String optionalText(JsonNode params, String field) {
        if (params == null) return null;
        JsonNode value = params.get(field);
        if (value == null || value.isNull()) return null;
        String text = value.asText();
        return text == null || text.isBlank() ? null : text;
    }

    private static boolean enabled(EndpointConfig endpoint) {
        return endpoint.enabled() == null || endpoint.enabled();
    }

    private static int priority(EndpointConfig endpoint) {
        return endpoint.priority();
    }

    private static String parentPath(String path) {
        int slash = path.lastIndexOf('/');
        if (slash <= 0) return "/";
        return path.substring(0, slash);
    }

    private static String joinPath(String parent, String name) {
        if (parent == null || parent.isBlank() || "/".equals(parent)) {
            return "/" + name;
        }
        String normalized = parent.endsWith("/")
                ? parent.substring(0, parent.length() - 1)
                : parent;
        return normalized + "/" + name;
    }

    private static String tempRemotePath(String remotePath, String transferId) {
        int slash = remotePath.lastIndexOf('/');
        String directory = slash >= 0 ? remotePath.substring(0, slash + 1) : "";
        String name = slash >= 0 ? remotePath.substring(slash + 1) : remotePath;
        return directory + "." + name + ".part-" + transferId;
    }

    private static String iso(long epochMillis) {
        return epochMillis > 0 ? Instant.ofEpochMilli(epochMillis).toString() : null;
    }

    private static long elapsedMs(long startedNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
    }

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank()
                ? error.getClass().getSimpleName()
                : message;
    }

    private static boolean equalsNullable(String first, String second) {
        return first == null ? second == null : first.equals(second);
    }

    private static DownloadMeta readMeta(Path path) {
        if (!Files.isRegularFile(path)) return null;
        try {
            return new ObjectMapper().readValue(path.toFile(), DownloadMeta.class);
        } catch (Exception error) {
            return null;
        }
    }

    private static void writeMeta(Path path, DownloadMeta meta) {
        try {
            new ObjectMapper().writeValue(path.toFile(), meta);
        } catch (Exception error) {
            log.debug("写入下载元数据失败 {}", path, error);
        }
    }

    private static void moveReplacing(Path source, Path target) throws IOException {
        try {
            Files.move(
                    source,
                    target,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
            );
        } catch (AtomicMoveNotSupportedException error) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static java.util.concurrent.ThreadFactory daemonFactory(String prefix) {
        AtomicInteger index = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, prefix + "-" + index.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    private static Map<String, Object> mapOf(Object... pairs) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int index = 0; index + 1 < pairs.length; index += 2) {
            result.put(String.valueOf(pairs[index]), pairs[index + 1]);
        }
        return result;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    // ------------------------------------------------------------------
    // 内部类型
    // ------------------------------------------------------------------

    @FunctionalInterface
    public interface EventSink {
        void emit(String method, Object params);
    }

    @FunctionalInterface
    private interface SftpOperation<T> {
        T run(SftpClient sftp, GroupRuntime group) throws Exception;
    }

    private static final class GroupRuntime {
        final EndpointGroupConfig config;
        final ReentrantLock lock = new ReentrantLock();
        final Map<String, EndpointRuntime> endpoints = new ConcurrentHashMap<>();
        volatile SftpConnection connection;
        volatile String activeEndpointId;
        volatile String preferredEndpointId;
        volatile long connectedAt;
        volatile boolean failoverInProgress;
        volatile ScheduledFuture<?> healthTask;

        GroupRuntime(EndpointGroupConfig config) {
            this.config = config;
        }
    }

    private static final class EndpointRuntime {
        final EndpointConfig config;
        volatile String state = "UNKNOWN";
        volatile String lastError;
        volatile ErrorKind lastErrorKind;
        volatile int consecutiveFailures;
        volatile long cooldownUntil;
        volatile long healthySince;
        volatile long lastCheckedAt;
        volatile long latencyMs;

        EndpointRuntime(EndpointConfig config) {
            this.config = config;
        }
    }

    private static final class TransferTask {
        final String id;
        final String groupId;
        final String direction;
        final String remotePath;
        final String localPath;
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        volatile long bytes;
        volatile long total;

        TransferTask(
                String id,
                String groupId,
                String direction,
                String remotePath,
                String localPath
        ) {
            this.id = id;
            this.groupId = groupId;
            this.direction = direction;
            this.remotePath = remotePath;
            this.localPath = localPath;
        }
    }

    private record DownloadMeta(String remotePath, long size, String modifiedAt) {
    }

    private static final class HealthResult {
        final String endpointId;
        final boolean ok;
        final ErrorKind kind;
        final String error;
        final long latencyMs;
        final String fingerprint;

        private HealthResult(
                String endpointId,
                boolean ok,
                ErrorKind kind,
                String error,
                long latencyMs,
                String fingerprint
        ) {
            this.endpointId = endpointId;
            this.ok = ok;
            this.kind = kind;
            this.error = error;
            this.latencyMs = latencyMs;
            this.fingerprint = fingerprint;
        }

        static HealthResult ok(String endpointId, long latencyMs, String fingerprint) {
            return new HealthResult(endpointId, true, null, null, latencyMs, fingerprint);
        }

        static HealthResult failed(
                String endpointId,
                ErrorKind kind,
                String error,
                long latencyMs,
                String fingerprint
        ) {
            return new HealthResult(endpointId, false, kind, error, latencyMs, fingerprint);
        }

        Map<String, Object> toMap() {
            return mapOf(
                    "endpointId", endpointId,
                    "ok", ok,
                    "state", ok ? "HEALTHY" : "UNHEALTHY",
                    "errorKind", kind == null ? null : kind.name(),
                    "error", error,
                    "latencyMs", latencyMs,
                    "fingerprint", fingerprint
            );
        }
    }

    /**
     * 轻量分类入口，避免健康检查直接依赖连接层内部实现。
     */
    private static final class ErrorClassifierHelper {
        static ErrorKind classify(Throwable error) {
            return com.b2bgateway.sftp.sftp.ErrorClassifier.classify(error);
        }
    }
}
