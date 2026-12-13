package com.b2bgateway.sftp;

import com.b2bgateway.sftp.rpc.RpcServer;
import com.b2bgateway.sftp.service.SftpService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

public final class Main {
    public static final int PROTOCOL_VERSION = 1;
    public static final String SIDECAR_VERSION = "0.1.0";

    private Main() {
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("org.slf4j.simpleLogger.defaultLogLevel", "warn");
        System.setProperty("org.slf4j.simpleLogger.logFile", "System.err");
        System.setProperty("org.slf4j.simpleLogger.showDateTime", "true");
        System.setProperty("org.slf4j.simpleLogger.dateTimeFormat", "yyyy-MM-dd'T'HH:mm:ss.SSSXXX");

        ObjectMapper mapper = new ObjectMapper();
        RpcServer server = new RpcServer(mapper);
        SftpService sftpService = new SftpService(mapper, server::notify);

        server.register("handshake", params -> {
            int clientProtocol = params == null ? PROTOCOL_VERSION : params.path("protocolVersion").asInt(0);
            if (clientProtocol != PROTOCOL_VERSION) {
                throw new RpcServer.RpcException(
                        RpcServer.INVALID_PARAMS,
                        "协议版本不兼容，客户端=" + clientProtocol + "，sidecar=" + PROTOCOL_VERSION
                );
            }

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("protocolVersion", PROTOCOL_VERSION);
            result.put("sidecarVersion", SIDECAR_VERSION);
            result.put("javaVersion", System.getProperty("java.version"));
            result.put("os", System.getProperty("os.name") + " " + System.getProperty("os.arch"));
            result.put("pid", ProcessHandle.current().pid());
            return result;
        });

        server.register("ping", params -> {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("pong", true);
            result.put("time", Instant.now().toString());
            return result;
        });

        server.register("groups.configure", sftpService::configure);
        server.register("connection.open", sftpService::open);
        server.register("connection.close", sftpService::close);
        server.register("connection.status", sftpService::status);
        server.register("health.check", sftpService::healthCheck);
        server.register("sftp.list", sftpService::list);
        server.register("sftp.stat", sftpService::stat);
        server.register("sftp.exists", sftpService::exists);
        server.register("sftp.mkdir", sftpService::mkdir);
        server.register("sftp.remove", sftpService::remove);
        server.register("sftp.rename", sftpService::rename);
        server.register("sftp.download", sftpService::download);
        server.register("sftp.upload", sftpService::upload);
        server.register("transfer.cancel", sftpService::cancelTransfer);
        server.register("hostkey.probe", sftpService::hostKeyProbe);

        server.register("shutdown", params -> {
            sftpService.close();
            Thread shutdownThread = new Thread(() -> {
                try {
                    Thread.sleep(120);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                System.exit(0);
            }, "sidecar-shutdown");
            shutdownThread.setDaemon(true);
            shutdownThread.start();

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", true);
            return result;
        });

        System.err.println("[sidecar] 启动完成，协议版本 " + PROTOCOL_VERSION);
        server.serve(System.in, System.out);
    }

    @SuppressWarnings("unused")
    private static String text(JsonNode node) {
        return node == null || node.isNull() ? null : node.asText();
    }
}
