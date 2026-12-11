import { execFileSync, spawnSync } from 'node:child_process';
import { existsSync, readdirSync, rmSync, statSync } from 'node:fs';
import { homedir, platform } from 'node:os';
import { join, resolve } from 'node:path';

const root = resolve(import.meta.dirname, '..');
const jar = join(root, 'sidecar', 'target', 'sftp-sidecar.jar');
const output = join(root, 'build', 'jre');

const MODULES = [
  'java.base',
  'java.desktop',
  'java.management',
  'java.naming',
  'java.rmi',
  'java.security.jgss',
  'java.sql',
  'jdk.crypto.ec',
  'jdk.unsupported',
].join(',');

function candidates() {
  const values = [
    process.env.JAVA21_HOME,
    process.env.JAVA_HOME,
    process.env.JDK21_HOME,
  ];

  const home = homedir();
  for (const base of [
    join(home, 'programs'),
    join(home, '.jdks'),
    '/usr/lib/jvm',
    '/Library/Java/JavaVirtualMachines',
  ]) {
    if (!existsSync(base)) continue;
    for (const entry of readdirSync(base)) {
      const full = join(base, entry);
      if (entry.toLowerCase().includes('21')) {
        values.push(full);
        values.push(join(full, 'Contents', 'Home'));
      }
    }
  }

  return [...new Set(values.filter(Boolean))];
}

function isJava21(home) {
  const java = join(home, 'bin', platform() === 'win32' ? 'java.exe' : 'java');
  const jlink = join(home, 'bin', platform() === 'win32' ? 'jlink.exe' : 'jlink');
  if (!existsSync(java) || !existsSync(jlink)) return false;
  const result = spawnSync(java, ['-version'], { encoding: 'utf8' });
  const version = `${result.stdout ?? ''}\n${result.stderr ?? ''}`;
  return /version "21\./.test(version);
}

function findJava21() {
  for (const candidate of candidates()) {
    if (isJava21(candidate)) return candidate;
  }
  throw new Error(
    '未找到 JDK 21。请设置 JAVA21_HOME，或安装 JDK 21 后重试。'
  );
}

if (!existsSync(jar)) {
  throw new Error(`未找到 sidecar jar：${jar}\n请先运行 npm run build:sidecar`);
}

const javaHome = findJava21();
console.log(`[jre] 使用 JDK 21: ${javaHome}`);

rmSync(output, { recursive: true, force: true });

const jlink = join(javaHome, 'bin', platform() === 'win32' ? 'jlink.exe' : 'jlink');
execFileSync(
  jlink,
  [
    '--module-path',
    join(javaHome, 'jmods'),
    '--add-modules',
    MODULES,
    '--output',
    output,
    '--strip-debug',
    '--no-header-files',
    '--no-man-pages',
    '--compress=zip-6',
  ],
  { stdio: 'inherit' }
);

function directorySize(path) {
  let total = 0;
  for (const entry of readdirSync(path, { withFileTypes: true })) {
    const full = join(path, entry.name);
    total += entry.isDirectory() ? directorySize(full) : statSync(full).size;
  }
  return total;
}

console.log(`[jre] 已生成 ${output}`);
console.log(
  `[jre] 大小约 ${(directorySize(output) / 1024 / 1024).toFixed(1)} MB`
);
