package com.b2bgateway.sftp.sftp;

import org.apache.sshd.common.SshException;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.concurrent.TimeoutException;

public final class ErrorClassifier {
    private ErrorClassifier() {
    }

    public static ErrorKind classify(Throwable error) {
        Throwable current = error;
        int depth = 0;

        while (current != null && depth++ < 12) {
            if (current instanceof UnknownHostException) {
                return ErrorKind.DNS_ERROR;
            }
            if (current instanceof ConnectException) {
                String message = lower(current.getMessage());
                return message.contains("refused")
                        ? ErrorKind.CONNECT_REFUSED
                        : ErrorKind.CONNECT_ERROR;
            }
            if (current instanceof NoRouteToHostException) {
                return ErrorKind.CONNECT_ERROR;
            }
            if (current instanceof SocketTimeoutException || current instanceof TimeoutException) {
                return ErrorKind.CONNECT_TIMEOUT;
            }
            if (current instanceof SftpException sftpError) {
                return switch (sftpError.getStatus()) {
                    case SftpConstants.SSH_FX_NO_SUCH_FILE -> ErrorKind.PATH_NOT_FOUND;
                    case SftpConstants.SSH_FX_PERMISSION_DENIED -> ErrorKind.PERMISSION_DENIED;
                    default -> ErrorKind.REMOTE_IO;
                };
            }
            if (current instanceof SshException sshError) {
                if (sshError.getDisconnectCode() == 14
                        || lower(sshError.getMessage()).contains("auth fail")) {
                    return ErrorKind.AUTH_FAILED;
                }
                if (lower(sshError.getMessage()).contains("key")) {
                    return ErrorKind.SSH_HANDSHAKE;
                }
            }

            String message = lower(current.getMessage());
            if (message.contains("auth fail")
                    || message.contains("authentication failed")
                    || message.contains("no more authentication")) {
                return ErrorKind.AUTH_FAILED;
            }
            if (message.contains("server key")
                    || message.contains("host key")
                    || message.contains("key verification")) {
                return ErrorKind.HOST_KEY_MISMATCH;
            }
            if (message.contains("unknown host")) {
                return ErrorKind.DNS_ERROR;
            }
            if (message.contains("connection refused")) {
                return ErrorKind.CONNECT_REFUSED;
            }
            if (message.contains("timed out") || message.contains("timeout")) {
                return ErrorKind.CONNECT_TIMEOUT;
            }
            if (message.contains("no such file") || message.contains("not found")) {
                return ErrorKind.PATH_NOT_FOUND;
            }
            if (message.contains("permission denied") || message.contains("access denied")) {
                return ErrorKind.PERMISSION_DENIED;
            }

            current = current.getCause();
        }

        return ErrorKind.UNKNOWN;
    }

    private static String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }
}
