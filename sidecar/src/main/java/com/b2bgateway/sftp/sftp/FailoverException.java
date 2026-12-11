package com.b2bgateway.sftp.sftp;

public final class FailoverException extends RuntimeException {
    private final ErrorKind kind;
    private final String endpointId;

    public FailoverException(ErrorKind kind, String endpointId, String message) {
        super(message);
        this.kind = kind;
        this.endpointId = endpointId;
    }

    public FailoverException(ErrorKind kind, String endpointId, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
        this.endpointId = endpointId;
    }

    public ErrorKind kind() {
        return kind;
    }

    public String endpointId() {
        return endpointId;
    }
}
