package com.b2bgateway.sftp;

import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.config.keys.AuthorizedKeysAuthenticator;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 本地测试用 SFTP 服务器：
 *
 * mvn -f sidecar/pom.xml test-compile
 * java -cp sidecar/target/test-classes:sidecar/target/sftp-sidecar.jar \
 *   com.b2bgateway.sftp.TestSftpServer 2222 /tmp/sftp-root
 *
 * 用户名 demo，密码 secret。
 */
public final class TestSftpServer {
    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 2222;
        Path root = Path.of(args.length > 1 ? args[1] : "/tmp/sftp-root");
        Files.createDirectories(root);

        SshServer server = SshServer.setUpDefaultServer();
        server.setHost("127.0.0.1");
        server.setPort(port);
        server.setKeyPairProvider(new SimpleGeneratorHostKeyProvider(
                Path.of(System.getProperty("java.io.tmpdir"), "sftp-test-hostkey.ser")
        ));
        server.setPasswordAuthenticator((username, password, session) ->
                "demo".equals(username) && "secret".equals(password)
        );
        if (args.length > 2) {
            server.setPublickeyAuthenticator(
                    new AuthorizedKeysAuthenticator(Path.of(args[2]))
            );
        }
        server.setFileSystemFactory(new VirtualFileSystemFactory(root));
        server.setSubsystemFactories(List.of(new SftpSubsystemFactory()));
        server.start();

        System.out.println("SFTP listening on 127.0.0.1:" + port + " root=" + root);
        System.out.println("username=demo password=secret");
        Thread.currentThread().join();
    }
}
