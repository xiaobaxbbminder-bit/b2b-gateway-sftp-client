import { EventEmitter } from 'node:events';
import type { ChildProcessWithoutNullStreams } from 'node:child_process';
import { createInterface, type Interface } from 'node:readline';

interface PendingRequest {
  resolve: (value: unknown) => void;
  reject: (reason: Error) => void;
  timer: NodeJS.Timeout | null;
}

interface RpcResponse {
  jsonrpc?: string;
  id?: number | string | null;
  result?: unknown;
  error?: {
    code?: number;
    message?: string;
  };
  method?: string;
  params?: unknown;
}

export interface JsonRpcClientEvents {
  notification: (message: { method: string; params: unknown }) => void;
  log: (line: string) => void;
  exit: (info: { code: number | null; signal: NodeJS.Signals | null }) => void;
}

/**
 * 基于 stdin/stdout 的 NDJSON JSON-RPC 客户端。
 */
export class JsonRpcClient extends EventEmitter {
  private readonly child: ChildProcessWithoutNullStreams;
  private readonly lines: Interface;
  private readonly pending = new Map<number, PendingRequest>();
  private nextId = 1;
  private disposed = false;

  constructor(child: ChildProcessWithoutNullStreams) {
    super();
    this.child = child;

    this.lines = createInterface({ input: child.stdout, crlfDelay: Infinity });
    this.lines.on('line', (line) => this.handleLine(line));

    child.stderr.setEncoding('utf8');
    child.stderr.on('data', (chunk: string) => {
      for (const line of chunk.split(/\r?\n/)) {
        if (line.trim()) this.emit('log', line);
      }
    });

    child.on('error', (error) => {
      this.emit('log', `[sidecar process error] ${error.message}`);
    });

    child.on('exit', (code, signal) => {
      this.dispose(new Error(`sidecar 已退出 (code=${code}, signal=${signal})`));
      this.emit('exit', { code, signal });
    });
  }

  request<T>(
    method: string,
    params?: unknown,
    timeoutMs = 15_000
  ): Promise<T> {
    if (this.disposed) {
      return Promise.reject(new Error('sidecar 连接已关闭'));
    }

    const id = this.nextId++;
    const payload: Record<string, unknown> = {
      jsonrpc: '2.0',
      id,
      method,
    };
    if (params !== undefined) payload.params = params;

    return new Promise<T>((resolve, reject) => {
      const timer =
        timeoutMs > 0
          ? setTimeout(() => {
              this.pending.delete(id);
              reject(new Error(`sidecar 请求超时：${method}`));
            }, timeoutMs)
          : null;

      this.pending.set(id, {
        resolve: (value) => resolve(value as T),
        reject,
        timer,
      });

      this.child.stdin.write(`${JSON.stringify(payload)}\n`, 'utf8', (error) => {
        if (!error) return;
        if (timer) clearTimeout(timer);
        this.pending.delete(id);
        reject(error);
      });
    });
  }

  notify(method: string, params?: unknown): void {
    if (this.disposed) return;
    const payload: Record<string, unknown> = { jsonrpc: '2.0', method };
    if (params !== undefined) payload.params = params;
    this.child.stdin.write(`${JSON.stringify(payload)}\n`, 'utf8');
  }

  dispose(reason: Error): void {
    if (this.disposed) return;
    this.disposed = true;

    for (const [id, pending] of this.pending) {
      if (pending.timer) clearTimeout(pending.timer);
      pending.reject(reason);
      this.pending.delete(id);
    }

    this.lines.close();
  }

  private handleLine(line: string): void {
    const trimmed = line.trim();
    if (!trimmed) return;

    let message: RpcResponse;
    try {
      message = JSON.parse(trimmed) as RpcResponse;
    } catch {
      this.emit('log', `[invalid sidecar output] ${trimmed}`);
      return;
    }

    if (message.method) {
      this.emit('notification', {
        method: message.method,
        params: message.params ?? null,
      });
      return;
    }

    if (typeof message.id !== 'number') {
      this.emit('log', `[unexpected sidecar message] ${trimmed}`);
      return;
    }

    const pending = this.pending.get(message.id);
    if (!pending) return;

    this.pending.delete(message.id);
    if (pending.timer) clearTimeout(pending.timer);

    if (message.error) {
      pending.reject(
        new Error(message.error.message || `sidecar 返回错误 ${message.error.code}`)
      );
      return;
    }

    pending.resolve(message.result);
  }
}
