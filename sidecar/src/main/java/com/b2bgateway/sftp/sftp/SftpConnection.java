package com.b2bgateway.sftp.sftp;

import com.b2bgateway.sftp.model.EndpointConfig;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.future.AuthFuture;
import org.apache.sshd.client.future.ConnectFuture;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.NamedResource;
import org.apache.sshd.common.config.keys.FilePasswordProvider;
import org.apache.sshd.common.util.security.SecurityUtils;
import org.apache.sshd.core.CoreModuleProperties;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.KeyPair;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 一个已认证的 SFTP 连接。所有底层的 SshClient 生命周期都由这里管理。
 */
public final class SftpConnection implements AutoCloseable {
    private final SshClient client;
    private final ClientSession session;
    private final SftpClient sftp;
    private final HostKeyPinningVerifier verifier;

    private SftpConnection(
            SshClient client,
            ClientSession session,
            SftpClient sftp,
            HostKeyPinningVerifier verifier
    ) {
        this.client = client;
        this.session = session;
        this.sftp = sftp;
        this.verifier = verifier;
    }

    public static SftpConnection connect(
            EndpointConfig endpoint,
            long timeoutMs,
            Consumer<String> onFingerprint
    ) {
        String endpointId = endpoint.id();
        String host = trim(endpoint.host());
        String username = trim(endpoint.username());
        if (host == null || username == null) {
            throw new FailoverException(
                    ErrorKind.CONNECT_ERROR,
                    endpointId,
                    "端点缺少 host 或 username"
            );
        }

        int port = endpoint.port() > 0 ? endpoint.port() : 22;
        long timeout = timeoutMs > 0 ? timeoutMs : 10_000;
        HostKeyPinningVerifier verifier =
                new HostKeyPinningVerifier(endpoint.hostKeyFingerprint(), onFingerprint);

        SshClient client = SshClient.setUpDefaultClient();
        client.setServerKeyVerifier(verifier);
        CoreModuleProperties.HEARTBEAT_INTERVAL.set(client, Duration.ofSeconds(15));
        CoreModuleProperties.HEARTBEAT_REPLY_WAIT.set(client, Duration.ofSeconds(10));
        CoreModuleProperties.NIO2_READ_TIMEOUT.set(client, Duration.ofSeconds(30));
        CoreModuleProperties.IDLE_TIMEOUT.set(client, Duration.ofMinutes(5));
        client.start();

        ClientSession session = null;
        try {
            ConnectFuture connect = client.connect(username, host, port);
            connect.verify(timeout, TimeUnit.MILLISECONDS);
            session = connect.getSession();

            applyAuthentication(session, endpoint);
            AuthFuture auth = session.auth();
            auth.verify(timeout, TimeUnit.MILLISECONDS);

            SftpClient sftp = SftpClientFactory.instance().createSftpClient(session);
            return new SftpConnection(client, session, sftp, verifier);
        } catch (Exception error) {
            if (session != null) {
                closeQuietly(session);
            }
            closeQuietly(client);

            if (error instanceof FailoverException failover) {
                throw failover;
            }

            if (verifier.isMismatch()) {
                throw new FailoverException(
                        ErrorKind.HOST_KEY_MISMATCH,
                        endpointId,
                        "Host Key 指纹不匹配，已阻止连接。观察到的指纹："
                                + verifier.getObservedFingerprint(),
                        error
                );
            }

            ErrorKind kind = ErrorClassifier.classify(error);
            throw new FailoverException(
                    kind,
                    endpointId,
                    "连接 " + host + ":" + port + " 失败：" + safeMessage(error),
                    error
            );
        }
    }

    public SftpClient sftp() {
        return sftp;
    }

    public ClientSession session() {
        return session;
    }

    public String observedFingerprint() {
        return verifier.getObservedFingerprint();
    }

    public boolean isOpen() {
        return session != null && session.isOpen() && sftp != null && !sftp.isClosing();
    }

    @Override
    public void close() {
        closeQuietly(sftp);
        closeQuietly(session);
        closeQuietly(client);
    }

    private static void applyAuthentication(ClientSession session, EndpointConfig endpoint)
            throws Exception {
        String authType = trim(endpoint.authType());
        boolean useKey = "privateKey".equalsIgnoreCase(authType)
                || (endpoint.privateKey() != null && !endpoint.privateKey().isBlank());

        if (useKey) {
            String privateKey = endpoint.privateKey();
            if (privateKey == null || privateKey.isBlank()) {
                throw new FailoverException(
                        ErrorKind.AUTH_FAILED,
                        endpoint.id(),
                        "端点选择了私钥认证，但未提供私钥"
                );
            }

            String passphrase = endpoint.privateKeyPassphrase();
            FilePasswordProvider passwordProvider = passphrase == null || passphrase.isEmpty()
                    ? FilePasswordProvider.EMPTY
                    : FilePasswordProvider.of(passphrase);

            try (InputStream input = new ByteArrayInputStream(
                    privateKey.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
                Iterable<KeyPair> identities = SecurityUtils.loadKeyPairIdentities(
                        null,
                        NamedResource.ofName("private-key"),
                        input,
                        passwordProvider
                );

                int count = 0;
                for (KeyPair identity : identities) {
                    session.addPublicKeyIdentity(identity);
                    count++;
                }
                if (count == 0) {
                    throw new FailoverException(
                            ErrorKind.AUTH_FAILED,
                            endpoint.id(),
                            "无法从提供的私钥中解析出身份"
                    );
                }
            } catch (FailoverException error) {
                throw error;
            } catch (Exception error) {
                throw new FailoverException(
                        ErrorKind.AUTH_FAILED,
                        endpoint.id(),
                        "无法加载私钥：" + safeMessage(error),
                        error
                );
            }
            return;
        }

        String password = endpoint.password();
        if (password == null) {
            password = "";
        }
        session.addPasswordIdentity(password);
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) return;
        try {
            closeable.close();
        } catch (Exception ignored) {
            // 关闭阶段的异常不覆盖原始错误
        }
    }

    private static String trim(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank()
                ? error.getClass().getSimpleName()
                : message;
    }
}
