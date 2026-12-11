package com.b2bgateway.sftp.rpc;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 基于 stdin/stdout 的 NDJSON JSON-RPC 服务端。
 * stdout 只允许输出协议消息，日志必须走 stderr。
 */
public final class RpcServer {
    public static final int PARSE_ERROR = -32700;
    public static final int INVALID_REQUEST = -32600;
    public static final int METHOD_NOT_FOUND = -32601;
    public static final int INVALID_PARAMS = -32602;
    public static final int INTERNAL_ERROR = -32603;

    private final ObjectMapper mapper;
    private final Map<String, Handler> handlers = new ConcurrentHashMap<>();
    private final ExecutorService executor;
    private final Object writeLock = new Object();
    private PrintWriter out;

    public RpcServer(ObjectMapper mapper) {
        this.mapper = mapper;
        AtomicInteger threadIndex = new AtomicInteger();
        this.executor = Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "rpc-worker-" + threadIndex.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
    }

    public RpcServer register(String method, Handler handler) {
        handlers.put(method, handler);
        return this;
    }

    public void serve(InputStream input, OutputStream output) throws IOException {
        this.out = new PrintWriter(
                new BufferedWriter(new OutputStreamWriter(output, StandardCharsets.UTF_8)),
                false
        );

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }

                JsonNode request;
                try {
                    request = mapper.readTree(line);
                } catch (JsonProcessingException error) {
                    sendError(NullNode.instance, PARSE_ERROR, "无法解析 JSON: " + error.getOriginalMessage());
                    continue;
                }

                if (!request.isObject() || !request.hasNonNull("method")) {
                    sendError(idOf(request), INVALID_REQUEST, "无效的 JSON-RPC 请求");
                    continue;
                }

                JsonNode id = idOf(request);
                String method = request.get("method").asText();
                JsonNode params = request.get("params");
                Handler handler = handlers.get(method);

                if (handler == null) {
                    if (!isNotification(id)) {
                        sendError(id, METHOD_NOT_FOUND, "未知方法: " + method);
                    }
                    continue;
                }

                executor.submit(() -> {
                    try {
                        Object result = handler.handle(params);
                        if (!isNotification(id)) {
                            sendResult(id, result);
                        }
                    } catch (RpcException error) {
                        if (!isNotification(id)) {
                            sendError(id, error.code(), error.getMessage());
                        }
                    } catch (Exception error) {
                        String message = error.getMessage() == null
                                ? error.getClass().getSimpleName()
                                : error.getMessage();
                        if (!isNotification(id)) {
                            sendError(id, INTERNAL_ERROR, message);
                        }
                    }
                });
            }
        } finally {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException error) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    public void notify(String method, Object params) {
        ObjectNode message = mapper.createObjectNode();
        message.put("jsonrpc", "2.0");
        message.put("method", method);
        message.set("params", mapper.valueToTree(params));
        write(message);
    }

    public void sendResult(JsonNode id, Object result) {
        ObjectNode response = mapper.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", id);
        response.set("result", mapper.valueToTree(result));
        write(response);
    }

    public void sendError(JsonNode id, int code, String message) {
        ObjectNode response = mapper.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", id == null ? NullNode.instance : id);
        ObjectNode error = mapper.createObjectNode();
        error.put("code", code);
        error.put("message", message);
        response.set("error", error);
        write(response);
    }

    private void write(ObjectNode message) {
        try {
            String payload = mapper.writeValueAsString(message);
            synchronized (writeLock) {
                out.println(payload);
                out.flush();
            }
        } catch (JsonProcessingException error) {
            System.err.println("[rpc] 序列化响应失败: " + error.getMessage());
        }
    }

    private static JsonNode idOf(JsonNode request) {
        if (request == null || !request.isObject()) {
            return NullNode.instance;
        }
        JsonNode id = request.get("id");
        return id == null ? NullNode.instance : id;
    }

    private static boolean isNotification(JsonNode id) {
        return id == null || id.isNull() || id.isMissingNode();
    }

    @FunctionalInterface
    public interface Handler {
        Object handle(JsonNode params) throws Exception;
    }

    public static final class RpcException extends RuntimeException {
        private final int code;

        public RpcException(int code, String message) {
            super(message);
            this.code = code;
        }

        public int code() {
            return code;
        }
    }
}
