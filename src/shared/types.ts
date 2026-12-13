export type SidecarStatus =
  | 'stopped'
  | 'starting'
  | 'ready'
  | 'error'
  | 'restarting';

export interface SidecarState {
  status: SidecarStatus;
  pid: number | null;
  version: string | null;
  javaVersion: string | null;
  protocolVersion: number | null;
  lastError: string | null;
  restarts: number;
}

export interface AppInfo {
  name: string;
  version: string;
  electron: string;
  node: string;
  chrome: string;
  platform: string;
}

export interface PingResult {
  pong: boolean;
  time: string;
}

export interface SidecarLogEntry {
  level: 'info' | 'warn' | 'error';
  message: string;
  time: string;
}

export interface SidecarNotification {
  method: string;
  params: unknown;
}

// ---------------------------------------------------------------------------
// 配置模型（渲染进程看到的版本不含密码/私钥）
// ---------------------------------------------------------------------------

export type AuthType = 'password' | 'privateKey';

export interface EndpointConfig {
  id: string;
  label: string;
  host: string;
  port: number;
  username: string;
  authType: AuthType;
  hostKeyFingerprint: string;
  priority: number;
  enabled: boolean;
  hasCredential: boolean;
}

export interface HealthCheckConfig {
  intervalMs: number;
  timeoutMs: number;
  probePath: string;
  writeProbe: boolean;
}

export interface FailoverConfig {
  maxAttempts: number;
  cooldownMs: number;
  failbackAfterMs: number;
  minDwellMs: number;
}

export interface EndpointGroupConfig {
  id: string;
  name: string;
  strategy: 'priority';
  healthCheck: HealthCheckConfig;
  failover: FailoverConfig;
  endpoints: EndpointConfig[];
}

export interface CredentialInput {
  endpointId: string;
  authType: AuthType;
  password?: string;
  privateKey?: string;
  privateKeyPassphrase?: string;
}

export interface SaveConfigPayload {
  groups: EndpointGroupConfig[];
  credentials: CredentialInput[];
}

export interface RemoteEntry {
  name: string;
  path: string;
  type: 'file' | 'directory' | 'symlink' | 'other';
  size: number;
  modifiedAt: string | null;
  permissions: string | null;
}

export interface LocalEntry {
  name: string;
  path: string;
  type: 'file' | 'directory' | 'symlink';
  size: number;
  modifiedAt: string | null;
}

export interface LocalListResponse {
  path: string;
  parent: string;
  separator: string;
  entries: LocalEntry[];
}

export interface ExistsResponse {
  exists: boolean;
  type: string | null;
  size: number;
}

export type OverwriteChoice = 'overwrite' | 'skip' | 'cancel';

export interface ConnectionInfo {
  groupId: string;
  endpointId: string;
  label: string;
  host: string;
  port: number;
  username: string;
  connectedAt: string;
  latencyMs: number;
  failover: boolean;
}

export interface ConnectionStatus {
  groupId: string;
  activeEndpointId: string | null;
  preferredEndpointId: string | null;
  connected: boolean;
  connectedAt: string | null;
  endpoints: Array<{
    endpointId: string;
    label: string;
    host: string;
    port: number;
    priority: number;
    enabled: boolean;
    state: string;
    lastError: string | null;
    lastCheckedAt: string | null;
    latencyMs: number;
  }>;
}

export interface HealthCheckResponse {
  groups: Array<{
    groupId: string;
    endpoints: Array<{
      endpointId: string;
      state: string;
      lastError: string | null;
      latencyMs: number;
      lastCheckedAt: string | null;
    }>;
  }>;
}

export interface ListResponse {
  groupId: string;
  path: string;
  entries: RemoteEntry[];
}

export interface TransferResult {
  transferId: string;
  direction: 'upload' | 'download';
  remotePath: string;
  localPath: string;
  bytes: number;
  total: number;
  status: 'completed';
}

export interface HostKeyProbeResult {
  groupId: string;
  endpointId: string;
  fingerprint: string;
}

export interface SecretStorageStatus {
  available: boolean;
  backend: string;
  warning: string | null;
}

export interface IpcApi {
  getAppInfo: () => Promise<AppInfo>;
  getSidecarState: () => Promise<SidecarState>;
  restartSidecar: () => Promise<SidecarState>;
  pingSidecar: () => Promise<PingResult>;
  onSidecarState: (callback: (state: SidecarState) => void) => () => void;
  onSidecarEvent: (
    callback: (event: SidecarNotification) => void
  ) => () => void;
  onSidecarLog: (callback: (entry: SidecarLogEntry) => void) => () => void;

  getConfig: () => Promise<EndpointGroupConfig[]>;
  saveConfig: (payload: SaveConfigPayload) => Promise<EndpointGroupConfig[]>;
  getSecretStorageStatus: () => Promise<SecretStorageStatus>;
  openConnection: (
    groupId: string,
    endpointId?: string
  ) => Promise<ConnectionInfo>;
  closeConnection: (groupId: string) => Promise<ConnectionStatus>;
  getConnectionStatus: (groupId: string) => Promise<ConnectionStatus>;
  checkHealth: (groupId?: string) => Promise<HealthCheckResponse>;
  listDirectory: (groupId: string, path: string) => Promise<ListResponse>;
  downloadFile: (
    groupId: string,
    remotePath: string,
    localPath: string,
    transferId?: string
  ) => Promise<TransferResult>;
  uploadFile: (
    groupId: string,
    localPath: string,
    remotePath: string,
    transferId?: string
  ) => Promise<TransferResult>;
  probeHostKey: (
    groupId: string,
    endpointId: string
  ) => Promise<HostKeyProbeResult>;
  cancelTransfer: (transferId: string) => Promise<{ cancelled: boolean }>;
  chooseDownloadPath: (suggestedName: string) => Promise<string | null>;
  chooseUploadFile: () => Promise<string | null>;

  getLocalHome: () => Promise<string>;
  listLocalDirectory: (path: string) => Promise<LocalListResponse>;
  chooseLocalDirectory: (currentPath?: string) => Promise<string | null>;
  localExists: (path: string) => Promise<boolean>;
  remoteExists: (groupId: string, path: string) => Promise<ExistsResponse>;
  confirmOverwrite: (fileName: string) => Promise<OverwriteChoice>;
}
