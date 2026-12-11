package com.b2bgateway.sftp.sftp;

import org.apache.sshd.client.keyverifier.ServerKeyVerifier;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.digest.BuiltinDigests;

import java.net.SocketAddress;
import java.security.PublicKey;
import java.util.Base64;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 将服务端 Host Key 指纹固定到端点配置上。
 * 如果配置为空，则采用首次使用信任（TOFU），并把观察到的指纹上报给 UI。
 */
public final class HostKeyPinningVerifier implements ServerKeyVerifier {
    private final String expectedFingerprint;
    private final Consumer<String> onObserved;
    private final AtomicBoolean observedOnce = new AtomicBoolean(false);
    private final AtomicBoolean mismatch = new AtomicBoolean(false);

    private volatile String observedFingerprint;
    private volatile String observedHex;

    public HostKeyPinningVerifier(String expectedFingerprint, Consumer<String> onObserved) {
        this.expectedFingerprint = expectedFingerprint;
        this.onObserved = onObserved;
    }

    @Override
    public boolean verifyServerKey(
            ClientSession session,
            SocketAddress remoteAddress,
            PublicKey serverKey
    ) {
        String sha256 = fingerprint(serverKey);
        String hex = hexFingerprint(serverKey);
        observedFingerprint = sha256;
        observedHex = hex;

        if (observedOnce.compareAndSet(false, true) && onObserved != null && sha256 != null) {
            onObserved.accept(sha256);
        }

        if (expectedFingerprint == null || expectedFingerprint.isBlank()) {
            return true;
        }

        boolean matches = matches(expectedFingerprint, sha256, hex);
        if (!matches) {
            mismatch.set(true);
        }
        return matches;
    }

    public boolean isMismatch() {
        return mismatch.get();
    }

    public String getObservedFingerprint() {
        return observedFingerprint;
    }

    public static String fingerprint(PublicKey key) {
        try {
            byte[] raw = KeyUtils.getRawFingerprint(BuiltinDigests.sha256, key);
            return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(raw);
        } catch (Exception error) {
            return null;
        }
    }

    private static String hexFingerprint(PublicKey key) {
        try {
            return KeyUtils.getFingerPrint(BuiltinDigests.sha256, key);
        } catch (Exception error) {
            return null;
        }
    }

    private static boolean matches(String expected, String sha256, String hex) {
        String normalized = expected.replaceAll("\\s+", "");
        if (sha256 != null && normalized.equalsIgnoreCase(sha256)) {
            return true;
        }

        if (normalized.regionMatches(true, 0, "SHA256:", 0, 7)) {
            return sha256 != null
                    && normalized.substring(7).equalsIgnoreCase(sha256.substring(7));
        }

        if (hex != null) {
            String expectedHex = normalized.replace(":", "")
                    .replaceAll("(?i)^SHA256", "")
                    .toLowerCase(Locale.ROOT);
            String actualHex = hex.replace(":", "").toLowerCase(Locale.ROOT);
            return expectedHex.equals(actualHex);
        }
        return false;
    }
}
