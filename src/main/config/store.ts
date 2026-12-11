import { app, safeStorage } from 'electron';
import { promises as fs } from 'node:fs';
import { join } from 'node:path';
import { randomUUID } from 'node:crypto';
import type {
  CredentialInput,
  EndpointConfig,
  EndpointGroupConfig,
  SaveConfigPayload,
} from '@shared/types';

interface PersistedSecret {
  password?: string;
  privateKey?: string;
  privateKeyPassphrase?: string;
}

interface PersistedSecrets {
  version: 1;
  entries: Record<string, { ciphertext: string }>;
}

interface PersistedConfig {
  version: 1;
  groups: EndpointGroupConfig[];
}

export interface SidecarEndpointConfig {
  id: string;
  label: string;
  host: string;
  port: number;
  username: string;
  authType: 'password' | 'privateKey';
  password: string | null;
  privateKey: string | null;
  privateKeyPassphrase: string | null;
  hostKeyFingerprint: string;
  priority: number;
  enabled: boolean;
}

export interface SidecarGroupConfig {
  id: string;
  name: string;
  strategy: 'priority';
  healthCheck: EndpointGroupConfig['healthCheck'];
  failover: EndpointGroupConfig['failover'];
  endpoints: SidecarEndpointConfig[];
}

export interface SecretStorageStatus {
  available: boolean;
  backend: string;
  warning: string | null;
}

const DEFAULT_HEALTH: EndpointGroupConfig['healthCheck'] = {
  intervalMs: 30_000,
  timeoutMs: 10_000,
  probePath: '/',
  writeProbe: false,
};

const DEFAULT_FAILOVER: EndpointGroupConfig['failover'] = {
  maxAttempts: 3,
  cooldownMs: 30_000,
  failbackAfterMs: 300_000,
  minDwellMs: 300_000,
};

export class ConfigStore {
  private readonly configPath = join(app.getPath('userData'), 'config.json');
  private readonly secretsPath = join(app.getPath('userData'), 'secrets.json');

  private groups: EndpointGroupConfig[] = [];
  private persistedSecrets = new Map<string, PersistedSecret>();
  private memorySecrets = new Map<string, PersistedSecret>();
  private encryptionAvailable = false;
  private encryptionBackend = 'unknown';
  private warning: string | null = null;

  async init(): Promise<void> {
    await fs.mkdir(app.getPath('userData'), { recursive: true });
    await this.detectEncryption();

    const config = await this.readJson<PersistedConfig>(this.configPath);
    if (config?.groups && Array.isArray(config.groups)) {
      this.groups = config.groups.map((group) => this.normalizeGroup(group));
    }

    const secrets = await this.readJson<PersistedSecrets>(this.secretsPath);
    if (secrets?.entries && typeof secrets.entries === 'object') {
      for (const [endpointId, entry] of Object.entries(secrets.entries)) {
        const secret = await this.decryptSecret(entry?.ciphertext);
        if (secret) this.persistedSecrets.set(endpointId, secret);
      }
    }
  }

  getGroups(): EndpointGroupConfig[] {
    return this.groups.map((group) => ({
      ...group,
      endpoints: group.endpoints.map((endpoint) => ({
        ...endpoint,
        hasCredential: this.hasCredential(endpoint.id),
      })),
    }));
  }

  getSecretStorageStatus(): SecretStorageStatus {
    return {
      available: this.encryptionAvailable,
      backend: this.encryptionBackend,
      warning: this.warning,
    };
  }

  getSidecarGroups(): SidecarGroupConfig[] {
    return this.groups.map((group) => ({
      id: group.id,
      name: group.name,
      strategy: group.strategy,
      healthCheck: group.healthCheck,
      failover: group.failover,
      endpoints: group.endpoints.map((endpoint) => {
        const secret = this.getSecret(endpoint.id);
        return {
          id: endpoint.id,
          label: endpoint.label,
          host: endpoint.host,
          port: endpoint.port,
          username: endpoint.username,
          authType: endpoint.authType,
          password: secret?.password ?? null,
          privateKey: secret?.privateKey ?? null,
          privateKeyPassphrase: secret?.privateKeyPassphrase ?? null,
          hostKeyFingerprint: endpoint.hostKeyFingerprint,
          priority: endpoint.priority,
          enabled: endpoint.enabled,
        };
      }),
    }));
  }

  async save(payload: SaveConfigPayload): Promise<EndpointGroupConfig[]> {
    const groups = (payload.groups ?? []).map((group) => this.normalizeGroup(group));
    this.validateGroups(groups);

    const liveEndpointIds = new Set(
      groups.flatMap((group) => group.endpoints.map((endpoint) => endpoint.id))
    );
    for (const endpointId of [...this.persistedSecrets.keys()]) {
      if (!liveEndpointIds.has(endpointId)) {
        this.persistedSecrets.delete(endpointId);
      }
    }
    for (const endpointId of [...this.memorySecrets.keys()]) {
      if (!liveEndpointIds.has(endpointId)) {
        this.memorySecrets.delete(endpointId);
      }
    }

    for (const credential of payload.credentials ?? []) {
      if (liveEndpointIds.has(credential.endpointId)) {
        this.applyCredential(credential);
      }
    }

    this.groups = groups;
    await this.persist();
    return this.getGroups();
  }

  private normalizeGroup(group: EndpointGroupConfig): EndpointGroupConfig {
    return {
      id: group.id?.trim() || randomUUID(),
      name: group.name?.trim() || '未命名端点组',
      strategy: 'priority',
      healthCheck: {
        ...DEFAULT_HEALTH,
        ...(group.healthCheck ?? {}),
      },
      failover: {
        ...DEFAULT_FAILOVER,
        ...(group.failover ?? {}),
      },
      endpoints: (group.endpoints ?? []).map((endpoint) =>
        this.normalizeEndpoint(endpoint)
      ),
    };
  }

  private normalizeEndpoint(endpoint: EndpointConfig): EndpointConfig {
    return {
      id: endpoint.id?.trim() || randomUUID(),
      label: endpoint.label?.trim() || endpoint.host || '未命名端点',
      host: endpoint.host?.trim() ?? '',
      port: endpoint.port > 0 ? endpoint.port : 22,
      username: endpoint.username?.trim() ?? '',
      authType: endpoint.authType === 'privateKey' ? 'privateKey' : 'password',
      hostKeyFingerprint: endpoint.hostKeyFingerprint?.trim() ?? '',
      priority: Number.isFinite(endpoint.priority) ? endpoint.priority : 100,
      enabled: endpoint.enabled !== false,
      hasCredential: Boolean(endpoint.hasCredential),
    };
  }

  private validateGroups(groups: EndpointGroupConfig[]): void {
    const groupIds = new Set<string>();
    const endpointIds = new Set<string>();

    for (const group of groups) {
      if (groupIds.has(group.id)) {
        throw new Error(`端点组 ID 重复：${group.id}`);
      }
      groupIds.add(group.id);

      for (const endpoint of group.endpoints) {
        if (endpointIds.has(endpoint.id)) {
          throw new Error(`端点 ID 重复：${endpoint.id}`);
        }
        endpointIds.add(endpoint.id);

        if (!endpoint.host) {
          throw new Error(`端点 ${endpoint.label} 缺少主机地址`);
        }
        if (!endpoint.username) {
          throw new Error(`端点 ${endpoint.label} 缺少用户名`);
        }
      }
    }
  }

  private applyCredential(credential: CredentialInput): void {
    const existing = this.getSecret(credential.endpointId) ?? {};
    const next: PersistedSecret = { ...existing };

    if (credential.password !== undefined) {
      next.password = credential.password || undefined;
    }
    if (credential.privateKey !== undefined) {
      next.privateKey = credential.privateKey || undefined;
    }
    if (credential.privateKeyPassphrase !== undefined) {
      next.privateKeyPassphrase = credential.privateKeyPassphrase || undefined;
    }

    if (!next.password && !next.privateKey) {
      this.persistedSecrets.delete(credential.endpointId);
      this.memorySecrets.delete(credential.endpointId);
      return;
    }

    if (this.encryptionAvailable) {
      this.persistedSecrets.set(credential.endpointId, next);
    } else {
      this.memorySecrets.set(credential.endpointId, next);
    }
  }

  private getSecret(endpointId: string): PersistedSecret | undefined {
    return (
      this.memorySecrets.get(endpointId) ?? this.persistedSecrets.get(endpointId)
    );
  }

  private hasCredential(endpointId: string): boolean {
    const secret = this.getSecret(endpointId);
    return Boolean(secret?.password || secret?.privateKey);
  }

  private async persist(): Promise<void> {
    const config: PersistedConfig = { version: 1, groups: this.groups };
    await fs.writeFile(this.configPath, JSON.stringify(config, null, 2), {
      encoding: 'utf8',
      mode: 0o600,
    });

    if (!this.encryptionAvailable) return;

    const entries: PersistedSecrets['entries'] = {};
    for (const [endpointId, secret] of this.persistedSecrets) {
      try {
        const ciphertext = (
          await safeStorage.encryptStringAsync(JSON.stringify(secret))
        ).toString('base64');
        entries[endpointId] = { ciphertext };
      } catch {
        this.warning = '写入系统凭据存储失败，部分凭据可能无法持久化';
      }
    }

    const secrets: PersistedSecrets = { version: 1, entries };
    await fs.writeFile(this.secretsPath, JSON.stringify(secrets, null, 2), {
      encoding: 'utf8',
      mode: 0o600,
    });
  }

  private async detectEncryption(): Promise<void> {
    try {
      this.encryptionAvailable = await safeStorage.isAsyncEncryptionAvailable();
      if (process.platform === 'linux') {
        const backend = safeStorage.getSelectedStorageBackend();
        this.encryptionBackend = backend;
        if (backend === 'basic_text' || backend === 'unknown') {
          this.encryptionAvailable = false;
          this.warning =
            '当前 Linux 环境没有可用的系统钥匙串，凭据只会保存在本次运行的内存中，重启后需要重新输入。';
        }
      } else {
        this.encryptionBackend = this.encryptionAvailable ? 'os-keychain' : 'unavailable';
      }
    } catch (error) {
      this.encryptionAvailable = false;
      this.encryptionBackend = 'unavailable';
      this.warning = `凭据加密不可用：${
        error instanceof Error ? error.message : String(error)
      }`;
    }
  }

  private async decryptSecret(
    ciphertext: string | undefined
  ): Promise<PersistedSecret | null> {
    if (!ciphertext || !this.encryptionAvailable) return null;
    try {
      const decrypted = await safeStorage.decryptStringAsync(
        Buffer.from(ciphertext, 'base64')
      );
      return JSON.parse(decrypted.result) as PersistedSecret;
    } catch {
      this.warning = '部分已保存凭据无法解密，请重新填写';
      return null;
    }
  }

  private async readJson<T>(path: string): Promise<T | null> {
    try {
      const text = await fs.readFile(path, 'utf8');
      return JSON.parse(text) as T;
    } catch (error) {
      const code = (error as NodeJS.ErrnoException).code;
      if (code !== 'ENOENT') {
        try {
          await fs.rename(path, `${path}.corrupt-${Date.now()}`);
        } catch {
          // 忽略备份失败
        }
      }
      return null;
    }
  }
}
