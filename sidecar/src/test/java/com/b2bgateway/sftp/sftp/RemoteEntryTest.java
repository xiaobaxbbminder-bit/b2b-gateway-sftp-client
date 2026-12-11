package com.b2bgateway.sftp.sftp;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RemoteEntryTest {
    @Test
    void buildsPathAndPermissionString() {
        RemoteEntry entry = RemoteEntry.from(
                "/in",
                "report.csv",
                false,
                false,
                128,
                Instant.parse("2026-01-01T00:00:00Z"),
                0644
        );

        assertEquals("/in/report.csv", entry.path());
        assertEquals("file", entry.type());
        assertEquals("-rw-r--r--", entry.permissions());
        assertEquals("128", String.valueOf(entry.size()));
    }

    @Test
    void marksDirectories() {
        RemoteEntry entry = RemoteEntry.from(
                "/",
                "in",
                true,
                false,
                0,
                null,
                0755
        );

        assertEquals("/in", entry.path());
        assertEquals("directory", entry.type());
        assertTrue(entry.permissions().startsWith("d"));
    }
}
