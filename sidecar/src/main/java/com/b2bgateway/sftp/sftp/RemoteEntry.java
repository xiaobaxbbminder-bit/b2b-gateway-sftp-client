package com.b2bgateway.sftp.sftp;

import java.time.Instant;

public record RemoteEntry(
        String name,
        String path,
        String type,
        long size,
        String modifiedAt,
        String permissions
) {
    public static RemoteEntry from(
            String parentPath,
            String name,
            boolean directory,
            boolean symbolicLink,
            long size,
            Instant modifiedAt,
            int permissions
    ) {
        String type = directory ? "directory" : symbolicLink ? "symlink" : "file";
        String path = join(parentPath, name);
        return new RemoteEntry(
                name,
                path,
                type,
                size,
                modifiedAt == null ? null : modifiedAt.toString(),
                permissions(permissions, directory, symbolicLink)
        );
    }

    private static String join(String parent, String name) {
        if (parent == null || parent.isBlank() || "/".equals(parent)) {
            return "/" + name;
        }
        String normalized = parent.endsWith("/")
                ? parent.substring(0, parent.length() - 1)
                : parent;
        return normalized + "/" + name;
    }

    private static String permissions(int mode, boolean directory, boolean symbolicLink) {
        if (mode <= 0) return null;
        StringBuilder value = new StringBuilder(10);
        value.append(directory ? 'd' : symbolicLink ? 'l' : '-');
        int[] bits = {0400, 0200, 0100, 0040, 0020, 0010, 0004, 0002, 0001};
        char[] symbols = {'r', 'w', 'x', 'r', 'w', 'x', 'r', 'w', 'x'};
        for (int index = 0; index < bits.length; index++) {
            value.append((mode & bits[index]) != 0 ? symbols[index] : '-');
        }
        return value.toString();
    }
}
