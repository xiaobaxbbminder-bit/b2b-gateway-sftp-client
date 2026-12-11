package com.b2bgateway.sftp.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 单个 SFTP 端点配置。凭据字段只存在于主进程与 Java sidecar 之间，
 * 不会发送到渲染进程，也不会写入日志。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record EndpointConfig(
        String id,
        String label,
        String host,
        int port,
        String username,
        String authType,
        String password,
        String privateKey,
        String privateKeyPassphrase,
        String hostKeyFingerprint,
        int priority,
        Boolean enabled
) {
}
