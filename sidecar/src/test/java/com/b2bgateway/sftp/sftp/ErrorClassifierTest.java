package com.b2bgateway.sftp.sftp;

import org.apache.sshd.common.SshException;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;
import org.junit.jupiter.api.Test;

import java.net.ConnectException;
import java.net.UnknownHostException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ErrorClassifierTest {
    @Test
    void authFailureMustNotFailover() {
        ErrorKind kind = ErrorClassifier.classify(new SshException("Auth fail"));
        assertEquals(ErrorKind.AUTH_FAILED, kind);
        assertFalse(kind.failoverEligible());
    }

    @Test
    void connectionRefusedShouldFailover() {
        ErrorKind kind = ErrorClassifier.classify(new ConnectException("Connection refused"));
        assertEquals(ErrorKind.CONNECT_REFUSED, kind);
        assertTrue(kind.failoverEligible());
    }

    @Test
    void unknownHostShouldFailover() {
        ErrorKind kind = ErrorClassifier.classify(new UnknownHostException("sftp.invalid"));
        assertEquals(ErrorKind.DNS_ERROR, kind);
        assertTrue(kind.failoverEligible());
    }

    @Test
    void permissionDeniedMustNotFailover() {
        ErrorKind kind = ErrorClassifier.classify(
                new SftpException(SftpConstants.SSH_FX_PERMISSION_DENIED, "Permission denied")
        );
        assertEquals(ErrorKind.PERMISSION_DENIED, kind);
        assertFalse(kind.failoverEligible());
    }

    @Test
    void missingPathMustNotFailover() {
        ErrorKind kind = ErrorClassifier.classify(
                new SftpException(SftpConstants.SSH_FX_NO_SUCH_FILE, "No such file")
        );
        assertEquals(ErrorKind.PATH_NOT_FOUND, kind);
        assertFalse(kind.failoverEligible());
    }
}
