import { EventEmitter } from 'node:events';
import { spawn, type ChildProcessWithoutNullStreams } from 'node:child_process';
import { delimiter, join } from 'node:path';
import type {
  SidecarLogEntry,
  SidecarNotification,
  SidecarState,
} from '@shared/types';
import { assertSidecarArtifacts, resolveSidecarPaths } from './paths';
import { JsonRpcClient } from './rpc-client';

interface HandshakeResult {
  protocolVersion: number;
  sidecarVersion: string;
  javaVersion: string;
}

const INITIAL_STATE: SidecarState = {
  status: 'stopped',
  pid: null,
  version: null,
  javaVersion: null,
  protocolVersion: null,
  lastError: null,
  restarts: 0,
};

export class SidecarManager extends EventEmitter {
  private state: SidecarState = { ...INITIAL_STATE };
  private child: ChildProcessWithoutNullStreams | null = null;
  private rpc: JsonRpcClient | null = null;
  private stopping = false;
  private starting = false;
  private startPromise: Promise<SidecarState> | null = null;
  private restartTimer: NodeJS.Timeout | null = null;
  private restartAttempts = 0;

  getState(): SidecarState {
    return { ...this.state };
  }

  async start(): Promise<SidecarState> {
    if (this.state.status === 'ready') return this.getState();
    if (this.startPromise) return this.startPromise;

    this.startPromise = this.spawnAndHandshake().finally(() => {
      this.startPromise = null;
    });

    return this.startPromise;
  }

  async restart(): Promise<SidecarState> {
    await this.stop();
    this.restartAttempts = 0;
    return this.start();
  }

  async stop(): Promise<void> {
    this.stopping = true;
    if (this.restartTimer) {
      clearTimeout(this.restartTimer);
      this.restartTimer = null;
    }

    const rpc = this.rpc;
    const child = this.child;
    this.rpc = null;
    this.child = null;

    if (rpc) {
      try {
        await rpc.request('shutdown', undefined, 1_500);
      } catch {
        // 忽略关闭超时，下面强制终止
      }
      rpc.dispose(new Error('sidecar 已停止'));
    }

    if (child && child.exitCode === null && child.signalCode === null) {
      child.kill();
      await new Promise<void>((resolve) => {
        const timer = setTimeout(() => {
          if (child.exitCode === null && child.signalCode === null) {
            child.kill('SIGKILL');
          }
          resolve();
        }, 1_500);
        child.once('exit', () => {
          clearTimeout(timer);
          resolve();
        });
      });
    }

    this.updateState({ ...INITIAL_STATE, restarts: this.state.restarts });
    this.stopping = false;
  }

  async ping(): Promise<{ pong: boolean; time: string }> {
    return this.call('ping', undefined, 5_000);
  }

  async call<T>(
    method: string,
    params?: unknown,
    timeoutMs = 30_000
  ): Promise<T> {
    if (!this.rpc || this.state.status !== 'ready') {
      throw new Error('sidecar 尚未就绪');
    }
    return this.rpc.request<T>(method, params, timeoutMs);
  }

  private async spawnAndHandshake(): Promise<SidecarState> {
    this.starting = true;
    const paths = resolveSidecarPaths();
    this.updateState({
      ...this.state,
      status: 'starting',
      lastError: null,
      version: null,
      javaVersion: null,
      protocolVersion: null,
    });

    try {
      assertSidecarArtifacts(paths);

      const env = { ...process.env };
      delete env.JAVA_TOOL_OPTIONS;

      const classPath = `${paths.jarPath}${delimiter}${join(
        paths.libDir,
        '*'
      )}`;

      const child = spawn(
        paths.javaPath,
        [
          '-Dfile.encoding=UTF-8',
          '-Dstdin.encoding=UTF-8',
          '-Dstdout.encoding=UTF-8',
          '-Dstderr.encoding=UTF-8',
          '-cp',
          classPath,
          'com.b2bgateway.sftp.Main',
        ],
        {
          stdio: ['pipe', 'pipe', 'pipe'],
          windowsHide: true,
          env,
        }
      );

      this.child = child;
      const rpc = new JsonRpcClient(child);
      this.rpc = rpc;

      rpc.on('notification', (event) => {
        this.emit('notification', event satisfies SidecarNotification);
      });
      rpc.on('log', (line) => {
        const entry: SidecarLogEntry = {
          level: 'info',
          message: line,
          time: new Date().toISOString(),
        };
        this.emit('log', entry);
      });
      rpc.on('exit', ({ code, signal }) => {
        this.handleUnexpectedExit(code, signal);
      });

      const handshake = await rpc.request<HandshakeResult>(
        'handshake',
        { client: 'electron', protocolVersion: 1 },
        10_000
      );

      if (handshake.protocolVersion !== 1) {
        throw new Error(
          `sidecar 协议版本不兼容：${handshake.protocolVersion}`
        );
      }

      this.restartAttempts = 0;
      this.starting = false;
      this.updateState({
        status: 'ready',
        pid: child.pid ?? null,
        version: handshake.sidecarVersion,
        javaVersion: handshake.javaVersion,
        protocolVersion: handshake.protocolVersion,
        lastError: null,
        restarts: this.state.restarts,
      });

      return this.getState();
    } catch (error) {
      const message = error instanceof Error ? error.message : String(error);
      this.rpc?.dispose(new Error(message));
      this.rpc = null;
      if (this.child) {
        this.child.kill();
        this.child = null;
      }
      this.starting = false;
      this.updateState({
        ...this.state,
        status: 'error',
        pid: null,
        lastError: message,
      });
      return this.getState();
    }
  }

  private handleUnexpectedExit(
    code: number | null,
    signal: NodeJS.Signals | null
  ): void {
    if (this.stopping) return;
    if (this.starting) {
      this.rpc = null;
      this.child = null;
      return;
    }

    this.rpc = null;
    this.child = null;
    this.restartAttempts += 1;
    const delay = Math.min(1_000 * 2 ** (this.restartAttempts - 1), 15_000);

    this.updateState({
      ...this.state,
      status: 'restarting',
      pid: null,
      lastError: `sidecar 意外退出 (code=${code}, signal=${signal})，${delay}ms 后重启`,
      restarts: this.state.restarts + 1,
    });

    this.restartTimer = setTimeout(() => {
      this.restartTimer = null;
      void this.spawnAndHandshake();
    }, delay);
  }

  private updateState(next: SidecarState): void {
    this.state = next;
    this.emit('state', this.getState());
  }
}
