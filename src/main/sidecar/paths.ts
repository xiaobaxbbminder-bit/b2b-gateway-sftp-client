import { app } from 'electron';
import { existsSync, readdirSync } from 'node:fs';
import { join } from 'node:path';

export interface SidecarPaths {
  jarPath: string;
  libDir: string;
  javaPath: string;
}

/**
 * 开发环境使用项目内 Maven 构建出的 jar、依赖目录和系统 Java；
 * 生产环境使用 electron-builder 复制到 resources 下的 jar、lib 与 jlink 运行时。
 */
export function resolveSidecarPaths(): SidecarPaths {
  const isDev = !app.isPackaged;
  const jarPath = isDev
    ? join(app.getAppPath(), 'sidecar', 'target', 'sftp-sidecar.jar')
    : join(process.resourcesPath, 'sidecar', 'sftp-sidecar.jar');

  const libDir = isDev
    ? join(app.getAppPath(), 'sidecar', 'target', 'lib')
    : join(process.resourcesPath, 'sidecar', 'lib');

  const javaPath =
    process.env.SFTP_SIDECAR_JAVA ||
    (isDev
      ? 'java'
      : join(
          process.resourcesPath,
          'jre',
          'bin',
          process.platform === 'win32' ? 'java.exe' : 'java'
        ));

  return { jarPath, libDir, javaPath };
}

export function assertSidecarArtifacts({
  jarPath,
  libDir,
  javaPath,
}: SidecarPaths): void {
  if (!existsSync(jarPath)) {
    throw new Error(
      `未找到 sidecar jar：${jarPath}\n请先运行 npm run build:sidecar`
    );
  }

  if (!existsSync(libDir)) {
    throw new Error(
      `未找到 sidecar 依赖目录：${libDir}\n请先运行 npm run build:sidecar`
    );
  }

  const jars = readdirSync(libDir).filter((name) => name.endsWith('.jar'));
  if (jars.length === 0) {
    throw new Error(`sidecar 依赖目录为空：${libDir}`);
  }

  if (javaPath !== 'java' && !existsSync(javaPath)) {
    throw new Error(`未找到 Java 运行时：${javaPath}`);
  }
}
