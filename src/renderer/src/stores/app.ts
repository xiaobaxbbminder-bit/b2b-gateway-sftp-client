import { defineStore } from 'pinia';
import type {
  AppInfo,
  ConnectionStatus,
  CredentialInput,
  EndpointGroupConfig,
  RemoteEntry,
  SecretStorageStatus,
  SidecarLogEntry,
  SidecarState,
  TransferResult,
} from '@shared/types';

export interface TimelineEvent {
  id: number;
  time: string;
  method: string;
  detail: string;
  level: 'info' | 'warn' | 'error';
}

export interface TransferItem {
  id: string;
  groupId: string;
  direction: 'upload' | 'download';
  remotePath: string;
  localPath: string;
  bytes: number;
  total: number;
  status: 'running' | 'completed' | 'failed';
  error?: string;
  startedAt: string;
}

const initialSidecarState: SidecarState = {
  status: 'stopped',
  pid: null,
  version: null,
  javaVersion: null,
  protocolVersion: null,
  lastError: null,
  restarts: 0,
};

const initialConnectionStatus = (groupId: string): ConnectionStatus => ({
  groupId,
  activeEndpointId: null,
  preferredEndpointId: null,
  connected: false,
  connectedAt: null,
  endpoints: [],
});

let eventId = 0;

function errorMessage(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}

function joinRemote(parent: string, name: string): string {
  if (parent === '/' || !parent) return `/${name}`;
  return `${parent.replace(/\/+$/, '')}/${name}`;
}

function parentOf(path: string): string {
  if (path === '/' || !path) return '/';
  const normalized = path.replace(/\/+$/, '');
  const index = normalized.lastIndexOf('/');
  return index <= 0 ? '/' : normalized.slice(0, index);
}

/**
 * Pinia 会把配置包装成响应式 Proxy，Electron IPC 的结构化克隆无法克隆 Proxy。
 * 所有要发送给主进程的配置都必须先转换为普通对象。
 */
function plainGroup(group: EndpointGroupConfig): EndpointGroupConfig {
  return {
    id: group.id,
    name: group.name,
    strategy: 'priority',
    healthCheck: { ...group.healthCheck },
    failover: { ...group.failover },
    endpoints: group.endpoints.map((endpoint) => ({
      id: endpoint.id,
      label: endpoint.label,
      host: endpoint.host,
      port: endpoint.port,
      username: endpoint.username,
      authType: endpoint.authType,
      hostKeyFingerprint: endpoint.hostKeyFingerprint,
      priority: endpoint.priority,
      enabled: endpoint.enabled,
      hasCredential: endpoint.hasCredential,
    })),
  };
}

function formatDetail(value: unknown): string {
  if (value === null || value === undefined) return '';
  if (typeof value === 'string') return value;
  try {
    const text = JSON.stringify(value);
    return text.length > 220 ? `${text.slice(0, 220)}…` : text;
  } catch {
    return String(value);
  }
}

export const useAppStore = defineStore('app', {
  state: () => ({
    appInfo: null as AppInfo | null,
    sidecar: { ...initialSidecarState } as SidecarState,
    secretStatus: null as SecretStorageStatus | null,
    groups: [] as EndpointGroupConfig[],
    selectedGroupId: null as string | null,
    connectionStates: {} as Record<string, ConnectionStatus>,
    manuallyDisconnected: {} as Record<string, boolean>,
    paths: {} as Record<string, string>,
    listings: {} as Record<string, RemoteEntry[]>,
    transfers: [] as TransferItem[],
    events: [] as TimelineEvent[],
    logs: [] as SidecarLogEntry[],
    loadingFiles: false,
    busy: false,
    error: '',
    initialized: false,
  }),

  getters: {
    selectedGroup(state): EndpointGroupConfig | null {
      return (
        state.groups.find((group) => group.id === state.selectedGroupId) ?? null
      );
    },
    selectedConnection(state): ConnectionStatus | null {
      if (!state.selectedGroupId) return null;
      return (
        state.connectionStates[state.selectedGroupId] ??
        initialConnectionStatus(state.selectedGroupId)
      );
    },
    selectedPath(state): string {
      if (!state.selectedGroupId) return '/';
      return state.paths[state.selectedGroupId] ?? '/';
    },
    selectedEntries(state): RemoteEntry[] {
      if (!state.selectedGroupId) return [];
      return state.listings[state.selectedGroupId] ?? [];
    },
    isConnected(): boolean {
      return Boolean(this.selectedConnection?.connected);
    },
    sidecarReady(state): boolean {
      return state.sidecar.status === 'ready';
    },
  },

  actions: {
    async init() {
      if (this.initialized) return;
      this.initialized = true;

      try {
        this.appInfo = await window.api.getAppInfo();
        this.sidecar = await window.api.getSidecarState();
        this.secretStatus = await window.api.getSecretStorageStatus();
        this.groups = await window.api.getConfig();

        window.api.onSidecarState((state) => {
          const previous = this.sidecar;
          this.sidecar = state;
          if (previous.status !== state.status) {
            this.pushEvent(
              'sidecar.state',
              `${previous.status} → ${state.status}`,
              state.status === 'error' ? 'error' : 'info'
            );
          }
          if (state.status === 'ready') {
            void this.refreshAllStatuses();
          }
        });

        window.api.onSidecarEvent((event) => {
          this.handleSidecarEvent(event.method, event.params);
        });

        window.api.onSidecarLog((entry) => {
          this.logs.unshift(entry);
          this.logs = this.logs.slice(0, 200);
        });

        if (this.groups.length > 0) {
          this.selectedGroupId = this.groups[0].id;
          this.paths[this.groups[0].id] = '/';
          await this.refreshAllStatuses();

          const selected = this.selectedGroupId;
          if (selected && this.connectionStates[selected]?.connected) {
            await this.refreshFiles(this.paths[selected] ?? '/', selected);
          }
        }

        this.pushEvent('app.ready', 'Electron 主进程与 Java sidecar 已连接');
      } catch (error) {
        this.error = errorMessage(error);
      }
    },

    pushEvent(
      method: string,
      params: unknown,
      level: TimelineEvent['level'] = 'info'
    ) {
      this.events.unshift({
        id: ++eventId,
        time: new Date().toISOString(),
        method,
        detail: formatDetail(params),
        level,
      });
      this.events = this.events.slice(0, 120);
    },

    selectGroup(groupId: string) {
      this.selectedGroupId = groupId;
      this.paths[groupId] ??= '/';
      this.error = '';
      void this.refreshStatus(groupId);
    },

    async saveGroup(
      group: EndpointGroupConfig,
      credentials: CredentialInput[]
    ) {
      this.busy = true;
      this.error = '';
      try {
        const index = this.groups.findIndex((item) => item.id === group.id);
        const nextGroups = this.groups.map(plainGroup);
        if (index >= 0) nextGroups[index] = plainGroup(group);
        else nextGroups.push(plainGroup(group));

        this.groups = await window.api.saveConfig({
          groups: nextGroups,
          credentials: credentials.map((credential) => ({ ...credential })),
        });
        this.selectedGroupId = group.id;
        this.paths[group.id] ??= '/';
        this.pushEvent('config.saved', group.name);
        await this.refreshStatus(group.id);
      } catch (error) {
        this.error = errorMessage(error);
        this.pushEvent('config.save.error', this.error, 'error');
        throw error;
      } finally {
        this.busy = false;
      }
    },

    async restartSidecar() {
      this.busy = true;
      this.error = '';
      try {
        this.sidecar = await window.api.restartSidecar();
        this.pushEvent('sidecar.restart', this.sidecar.status);
      } catch (error) {
        this.error = errorMessage(error);
        this.pushEvent('sidecar.restart.error', this.error, 'error');
      } finally {
        this.busy = false;
      }
    },

    async deleteGroup(groupId: string) {
      this.busy = true;
      this.error = '';
      try {
        const nextGroups = this.groups
          .filter((group) => group.id !== groupId)
          .map(plainGroup);
        this.groups = await window.api.saveConfig({
          groups: nextGroups,
          credentials: [],
        });
        delete this.connectionStates[groupId];
        delete this.paths[groupId];
        delete this.listings[groupId];
        if (this.selectedGroupId === groupId) {
          this.selectedGroupId = this.groups[0]?.id ?? null;
        }
        this.pushEvent('config.deleted', groupId);
      } catch (error) {
        this.error = errorMessage(error);
        throw error;
      } finally {
        this.busy = false;
      }
    },

    async connect(groupId?: string) {
      const targetGroupId = groupId ?? this.selectedGroupId ?? undefined;
      if (!targetGroupId) return;
      this.busy = true;
      this.error = '';
      try {
        const info = await window.api.openConnection(targetGroupId);
        this.manuallyDisconnected[targetGroupId] = false;
        this.pushEvent(
          'connection.open',
          `${info.label} · ${info.host}:${info.port}${
            info.failover ? '（已故障转移）' : ''
          }`
        );
        await this.refreshStatus(targetGroupId);
        this.paths[targetGroupId] = '/';
        await this.refreshFiles('/', targetGroupId);
      } catch (error) {
        this.error = errorMessage(error);
        this.pushEvent('connection.error', this.error, 'error');
        await this.refreshStatus(targetGroupId);
      } finally {
        this.busy = false;
      }
    },

    async switchEndpoint(endpointId: string, groupId?: string) {
      const targetGroupId = groupId ?? this.selectedGroupId ?? undefined;
      if (!targetGroupId) return;
      this.busy = true;
      this.error = '';
      try {
        const info = await window.api.openConnection(
          targetGroupId,
          endpointId
        );
        this.manuallyDisconnected[targetGroupId] = false;
        this.pushEvent(
          'connection.switch',
          `手动切换到 ${info.label} · ${info.host}:${info.port}`
        );
        await this.refreshStatus(targetGroupId);
        this.paths[targetGroupId] = '/';
        await this.refreshFiles('/', targetGroupId);
      } catch (error) {
        this.error = errorMessage(error);
        this.pushEvent('connection.switch.error', this.error, 'error');
        await this.refreshStatus(targetGroupId);
      } finally {
        this.busy = false;
      }
    },

    async disconnect(groupId?: string) {
      const targetGroupId = groupId ?? this.selectedGroupId ?? undefined;
      if (!targetGroupId) return;
      this.busy = true;
      try {
        const status = await window.api.closeConnection(targetGroupId);
        this.manuallyDisconnected[targetGroupId] = true;
        this.connectionStates[targetGroupId] = {
          ...status,
          connected: false,
          activeEndpointId: null,
          endpoints: status.endpoints.map((endpoint) => ({
            ...endpoint,
            state: 'DISCONNECTED',
            lastError: null,
          })),
        };
        this.pushEvent('connection.closed', targetGroupId);
      } catch (error) {
        this.error = errorMessage(error);
      } finally {
        this.busy = false;
      }
    },

    async checkHealth(groupId?: string) {
      const targetGroupId = groupId ?? this.selectedGroupId ?? undefined;
      if (!targetGroupId) return;
      this.busy = true;
      this.error = '';
      try {
        await window.api.checkHealth(targetGroupId);
        await this.refreshStatus(targetGroupId);
        this.pushEvent('health.checked', targetGroupId);
      } catch (error) {
        this.error = errorMessage(error);
        this.pushEvent('health.error', this.error, 'error');
      } finally {
        this.busy = false;
      }
    },

    async refreshAllStatuses() {
      await Promise.all(
        this.groups.map((group) => this.refreshStatus(group.id))
      );
    },

    async refreshStatus(groupId: string) {
      if (this.sidecar.status !== 'ready') return;
      try {
        this.connectionStates[groupId] =
          await window.api.getConnectionStatus(groupId);
      } catch {
        this.connectionStates[groupId] =
          this.connectionStates[groupId] ?? initialConnectionStatus(groupId);
      }
    },

    async refreshFiles(path?: string, groupId?: string) {
      const targetGroupId = groupId ?? this.selectedGroupId ?? undefined;
      if (!targetGroupId) return;
      if (this.sidecar.status !== 'ready') {
        this.error = 'sidecar 尚未就绪';
        return;
      }

      const target = path ?? this.paths[targetGroupId] ?? '/';
      this.loadingFiles = true;
      this.error = '';
      try {
        const response = await window.api.listDirectory(targetGroupId, target);
        this.listings[targetGroupId] = response.entries;
        this.paths[targetGroupId] = response.path;
      } catch (error) {
        this.error = errorMessage(error);
        this.pushEvent('sftp.list.error', this.error, 'error');
      } finally {
        this.loadingFiles = false;
      }
    },

    async openEntry(entry: RemoteEntry) {
      if (entry.type === 'directory') {
        await this.refreshFiles(entry.path);
      }
    },

    async goUp() {
      await this.refreshFiles(parentOf(this.selectedPath));
    },

    async goRoot() {
      await this.refreshFiles('/');
    },

    async download(entry: RemoteEntry) {
      const groupId = this.selectedGroupId;
      if (!groupId) return;

      const localPath = await window.api.chooseDownloadPath(entry.name);
      if (!localPath) return;

      const transfer: TransferItem = {
        id: crypto.randomUUID(),
        groupId,
        direction: 'download',
        remotePath: entry.path,
        localPath,
        bytes: 0,
        total: entry.size,
        status: 'running',
        startedAt: new Date().toISOString(),
      };
      this.transfers.unshift(transfer);
      this.transfers = this.transfers.slice(0, 50);
      this.pushEvent('transfer.start', `下载 ${entry.path}`);

      try {
        const result = await window.api.downloadFile(
          groupId,
          entry.path,
          localPath,
          transfer.id
        );
        this.applyTransferResult(result);
        this.pushEvent(
          'transfer.completed',
          `下载完成 · ${entry.name} · ${result.bytes} 字节`
        );
      } catch (error) {
        this.failTransfer(transfer.id, errorMessage(error));
      }
    },

    async upload() {
      const groupId = this.selectedGroupId;
      if (!groupId) return;

      const localPath = await window.api.chooseUploadFile();
      if (!localPath) return;

      const name = localPath.split(/[\\/]/).pop() || 'upload.bin';
      const remotePath = joinRemote(this.selectedPath, name);
      const transfer: TransferItem = {
        id: crypto.randomUUID(),
        groupId,
        direction: 'upload',
        remotePath,
        localPath,
        bytes: 0,
        total: 0,
        status: 'running',
        startedAt: new Date().toISOString(),
      };
      this.transfers.unshift(transfer);
      this.transfers = this.transfers.slice(0, 50);
      this.pushEvent('transfer.start', `上传 ${name}`);

      try {
        const result = await window.api.uploadFile(
          groupId,
          localPath,
          remotePath,
          transfer.id
        );
        this.applyTransferResult(result);
        this.pushEvent(
          'transfer.completed',
          `上传完成 · ${name} · ${result.bytes} 字节`
        );
        await this.refreshFiles();
      } catch (error) {
        this.failTransfer(transfer.id, errorMessage(error));
      }
    },

    async cancelTransfer(transferId: string) {
      try {
        await window.api.cancelTransfer(transferId);
        const transfer = this.transfers.find((item) => item.id === transferId);
        if (transfer) {
          transfer.status = 'failed';
          transfer.error = '已取消';
        }
      } catch (error) {
        this.error = errorMessage(error);
      }
    },

    applyTransferResult(result: TransferResult) {
      const transfer = this.transfers.find((item) => item.id === result.transferId);
      if (transfer) {
        transfer.bytes = result.bytes;
        transfer.total = result.total;
        transfer.status = 'completed';
        transfer.error = undefined;
      }
    },

    failTransfer(transferId: string, error: string) {
      const transfer = this.transfers.find((item) => item.id === transferId);
      if (transfer) {
        transfer.status = 'failed';
        transfer.error = error;
      }
      this.error = error;
      this.pushEvent('transfer.failed', error, 'error');
    },

    handleSidecarEvent(method: string, params: unknown) {
      const payload = (params ?? {}) as Record<string, unknown>;
      const groupId = typeof payload.groupId === 'string' ? payload.groupId : null;

      switch (method) {
        case 'endpoint.state': {
          if (!groupId) break;
          const status =
            this.connectionStates[groupId] ?? initialConnectionStatus(groupId);
          const endpointId = String(payload.endpointId ?? '');
          const existing = status.endpoints.find(
            (endpoint) => endpoint.endpointId === endpointId
          );
          if (existing) {
            existing.state = String(payload.state ?? existing.state);
            existing.lastError =
              (payload.lastError as string | null) ?? null;
            existing.lastCheckedAt =
              (payload.lastCheckedAt as string | null) ?? null;
            existing.latencyMs = Number(payload.latencyMs ?? 0);
            existing.label = String(payload.label ?? existing.label);
          }
          this.connectionStates[groupId] = { ...status };
          break;
        }

        case 'connection.state': {
          if (!groupId) break;
          const status =
            this.connectionStates[groupId] ?? initialConnectionStatus(groupId);
          const state = String(payload.state ?? '');
          if (state === 'connected') {
            status.connected = true;
            status.activeEndpointId = String(payload.endpointId ?? '');
            status.connectedAt = (payload.connectedAt as string | null) ?? null;
            this.manuallyDisconnected[groupId] = false;
          } else if (state === 'error' || state === 'lost') {
            status.connected = false;
            status.activeEndpointId = null;
            this.manuallyDisconnected[groupId] = false;
            this.pushEvent(method, payload, 'error');
          } else if (state === 'failing_over') {
            status.connected = false;
            this.manuallyDisconnected[groupId] = false;
            this.pushEvent(
              'failover.triggered',
              `端点 ${String(payload.endpointId ?? '')} 不可用，正在切换`
            );
          }
          this.connectionStates[groupId] = { ...status };
          break;
        }

        case 'failover.occurred':
          this.pushEvent(
            method,
            `${String(payload.from ?? '无')} → ${String(payload.to ?? '')} · ${String(
              payload.reason ?? ''
            )}`
          );
          break;

        case 'failover.triggered':
          this.pushEvent(method, payload, 'warn');
          break;

        case 'hostkey.observed': {
          const trusted = Boolean(payload.trusted);
          this.pushEvent(
            'hostkey.observed',
            `${String(payload.endpointId ?? '')} · ${String(
              payload.fingerprint ?? ''
            )}${trusted ? '' : '（未固定，请在配置中保存指纹）'}`,
            trusted ? 'info' : 'warn'
          );
          break;
        }

        case 'transfer.progress': {
          const transferId = String(payload.transferId ?? '');
          let transfer = this.transfers.find((item) => item.id === transferId);
          if (!transfer) {
            transfer = {
              id: transferId,
              groupId: groupId ?? '',
              direction:
                payload.direction === 'upload' ? 'upload' : 'download',
              remotePath: String(payload.remotePath ?? ''),
              localPath: String(payload.localPath ?? ''),
              bytes: 0,
              total: 0,
              status: 'running',
              startedAt: new Date().toISOString(),
            };
            this.transfers.unshift(transfer);
          }
          transfer.bytes = Number(payload.bytes ?? 0);
          transfer.total = Number(payload.total ?? 0);
          break;
        }

        case 'transfer.completed': {
          const transferId = String(payload.transferId ?? '');
          const transfer = this.transfers.find(
            (item) => item.id === transferId
          );
          if (transfer) {
            transfer.bytes = Number(payload.bytes ?? transfer.bytes);
            transfer.total = Number(payload.total ?? transfer.total);
            transfer.status = 'completed';
          }
          break;
        }

        case 'transfer.failed': {
          const transferId = String(payload.transferId ?? '');
          this.failTransfer(
            transferId,
            String(payload.error ?? '传输失败')
          );
          break;
        }

        case 'groups.configured':
          void this.refreshAllStatuses();
          break;

        case 'health.checked':
          break;

        default:
          this.pushEvent(method, params);
      }
    },
  },
});
