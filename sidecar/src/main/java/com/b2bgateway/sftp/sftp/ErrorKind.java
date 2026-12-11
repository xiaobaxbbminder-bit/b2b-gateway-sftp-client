package com.b2bgateway.sftp.sftp;

public enum ErrorKind {
    DNS_ERROR(true),
    CONNECT_TIMEOUT(true),
    CONNECT_REFUSED(true),
    CONNECT_ERROR(true),
    SSH_HANDSHAKE(true),
    AUTH_FAILED(false),
    HOST_KEY_MISMATCH(false),
    PATH_NOT_FOUND(false),
    PERMISSION_DENIED(false),
    TRANSFER_ERROR(true),
    REMOTE_IO(true),
    CANCELLED(false),
    UNKNOWN(true);

    private final boolean failoverEligible;

    ErrorKind(boolean failoverEligible) {
        this.failoverEligible = failoverEligible;
    }

    public boolean failoverEligible() {
        return failoverEligible;
    }
}
