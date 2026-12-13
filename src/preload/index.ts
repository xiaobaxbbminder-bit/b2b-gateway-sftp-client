import { contextBridge, ipcRenderer } from 'electron';
import type {
  AppInfo,
  ConnectionInfo,
  ConnectionStatus,
  EndpointGroupConfig,
  ExistsResponse,
  HealthCheckResponse,
  HostKeyProbeResult,
  IpcApi,
  ListResponse,
  LocalListResponse,
  OverwriteChoice,
  PingResult,
  SaveConfigPayload,
  SecretStorageStatus,
  SidecarLogEntry,
  SidecarNotification,
  SidecarState,
  TransferResult,
} from '@shared/types';

const api: IpcApi = {
  getAppInfo: () => ipcRenderer.invoke('app:get-info') as Promise<AppInfo>,
  getSidecarState: () =>
    ipcRenderer.invoke('sidecar:get-state') as Promise<SidecarState>,
  restartSidecar: () =>
    ipcRenderer.invoke('sidecar:restart') as Promise<SidecarState>,
  pingSidecar: () =>
    ipcRenderer.invoke('sidecar:ping') as Promise<PingResult>,
  onSidecarState: (callback) => {
    const listener = (_event: Electron.IpcRendererEvent, state: SidecarState) =>
      callback(state);
    ipcRenderer.on('sidecar:state', listener);
    return () => ipcRenderer.removeListener('sidecar:state', listener);
  },
  onSidecarEvent: (callback) => {
    const listener = (
      _event: Electron.IpcRendererEvent,
      payload: SidecarNotification
    ) => callback(payload);
    ipcRenderer.on('sidecar:event', listener);
    return () => ipcRenderer.removeListener('sidecar:event', listener);
  },
  onSidecarLog: (callback) => {
    const listener = (_event: Electron.IpcRendererEvent, entry: SidecarLogEntry) =>
      callback(entry);
    ipcRenderer.on('sidecar:log', listener);
    return () => ipcRenderer.removeListener('sidecar:log', listener);
  },

  getConfig: () =>
    ipcRenderer.invoke('config:get') as Promise<EndpointGroupConfig[]>,
  saveConfig: (payload: SaveConfigPayload) =>
    ipcRenderer.invoke('config:save', payload) as Promise<EndpointGroupConfig[]>,
  getSecretStorageStatus: () =>
    ipcRenderer.invoke('config:secret-status') as Promise<SecretStorageStatus>,

  openConnection: (groupId: string, endpointId?: string) =>
    ipcRenderer.invoke('connection:open', groupId, endpointId) as Promise<ConnectionInfo>,
  closeConnection: (groupId: string) =>
    ipcRenderer.invoke('connection:close', groupId) as Promise<ConnectionStatus>,
  getConnectionStatus: (groupId: string) =>
    ipcRenderer.invoke('connection:status', groupId) as Promise<ConnectionStatus>,
  checkHealth: (groupId?: string) =>
    ipcRenderer.invoke('health:check', groupId) as Promise<HealthCheckResponse>,

  listDirectory: (groupId: string, path: string) =>
    ipcRenderer.invoke('sftp:list', groupId, path) as Promise<ListResponse>,
  downloadFile: (
    groupId: string,
    remotePath: string,
    localPath: string,
    transferId?: string
  ) =>
    ipcRenderer.invoke(
      'sftp:download',
      groupId,
      remotePath,
      localPath,
      transferId
    ) as Promise<TransferResult>,
  uploadFile: (
    groupId: string,
    localPath: string,
    remotePath: string,
    transferId?: string
  ) =>
    ipcRenderer.invoke(
      'sftp:upload',
      groupId,
      localPath,
      remotePath,
      transferId
    ) as Promise<TransferResult>,
  probeHostKey: (groupId: string, endpointId: string) =>
    ipcRenderer.invoke('sftp:hostkey-probe', groupId, endpointId) as Promise<HostKeyProbeResult>,
  cancelTransfer: (transferId: string) =>
    ipcRenderer.invoke('transfer:cancel', transferId) as Promise<{ cancelled: boolean }>,

  chooseDownloadPath: (suggestedName: string) =>
    ipcRenderer.invoke('dialog:download-path', suggestedName) as Promise<string | null>,
  chooseUploadFile: () =>
    ipcRenderer.invoke('dialog:upload-file') as Promise<string | null>,

  getLocalHome: () =>
    ipcRenderer.invoke('local:home') as Promise<string>,
  listLocalDirectory: (path: string) =>
    ipcRenderer.invoke('local:list', path) as Promise<LocalListResponse>,
  chooseLocalDirectory: (currentPath?: string) =>
    ipcRenderer.invoke('local:choose-directory', currentPath) as Promise<string | null>,
  localExists: (path: string) =>
    ipcRenderer.invoke('local:exists', path) as Promise<boolean>,
  remoteExists: (groupId: string, path: string) =>
    ipcRenderer.invoke('remote:exists', groupId, path) as Promise<ExistsResponse>,
  confirmOverwrite: (fileName: string) =>
    ipcRenderer.invoke('dialog:overwrite', fileName) as Promise<OverwriteChoice>,
};

contextBridge.exposeInMainWorld('api', api);
