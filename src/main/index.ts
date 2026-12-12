import {
  app,
  BrowserWindow,
  dialog,
  ipcMain,
  Menu,
  type OpenDialogOptions,
} from 'electron';
import { basename, join } from 'node:path';
import type {
  AppInfo,
  ConnectionInfo,
  ConnectionStatus,
  HealthCheckResponse,
  HostKeyProbeResult,
  ListResponse,
  SaveConfigPayload,
  SidecarLogEntry,
  SidecarNotification,
  SidecarState,
  TransferResult,
} from '@shared/types';
import { ConfigStore } from './config/store';
import { SidecarManager } from './sidecar/manager';

const sidecar = new SidecarManager();
const configStore = new ConfigStore();
let mainWindow: BrowserWindow | null = null;
let quitting = false;

function broadcast(channel: string, payload: unknown): void {
  for (const window of BrowserWindow.getAllWindows()) {
    if (!window.isDestroyed()) {
      window.webContents.send(channel, payload);
    }
  }
}

function createWindow(): void {
  mainWindow = new BrowserWindow({
    width: 1280,
    height: 840,
    minWidth: 1080,
    minHeight: 700,
    show: false,
    autoHideMenuBar: true,
    backgroundColor: '#11131a',
    title: 'B2B Gateway SFTP Client',
    webPreferences: {
      preload: join(__dirname, '../preload/index.js'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
    },
  });

  mainWindow.once('ready-to-show', () => mainWindow?.show());
  mainWindow.on('closed', () => {
    mainWindow = null;
  });

  if (process.env.ELECTRON_RENDERER_URL) {
    void mainWindow.loadURL(process.env.ELECTRON_RENDERER_URL);
    mainWindow.webContents.openDevTools({ mode: 'detach' });
  } else {
    void mainWindow.loadFile(join(__dirname, '../renderer/index.html'));
  }
}

async function configureSidecar(): Promise<void> {
  try {
    await sidecar.call(
      'groups.configure',
      { groups: configStore.getSidecarGroups() },
      15_000
    );
  } catch (error) {
    console.error('[main] 重新配置 sidecar 失败:', error);
  }
}

function registerIpc(): void {
  ipcMain.handle('app:get-info', (): AppInfo => ({
    name: app.getName(),
    version: app.getVersion(),
    electron: process.versions.electron,
    node: process.versions.node,
    chrome: process.versions.chrome,
    platform: process.platform,
  }));

  ipcMain.handle('sidecar:get-state', (): SidecarState => sidecar.getState());
  ipcMain.handle('sidecar:restart', (): Promise<SidecarState> => sidecar.restart());
  ipcMain.handle('sidecar:ping', () => sidecar.ping());

  ipcMain.handle('config:get', () => configStore.getGroups());
  ipcMain.handle(
    'config:save',
    async (_event, payload: SaveConfigPayload) => {
      const groups = await configStore.save(payload);
      await configureSidecar();
      return groups;
    }
  );
  ipcMain.handle('config:secret-status', () =>
    configStore.getSecretStorageStatus()
  );

  ipcMain.handle(
    'connection:open',
    (_event, groupId: string, endpointId?: string) =>
      sidecar.call<ConnectionInfo>(
        'connection.open',
        { groupId, endpointId },
        60_000
      )
  );
  ipcMain.handle('connection:close', (_event, groupId: string) =>
    sidecar.call<ConnectionStatus>('connection.close', { groupId })
  );
  ipcMain.handle('connection:status', (_event, groupId: string) =>
    sidecar.call<ConnectionStatus>('connection.status', { groupId })
  );
  ipcMain.handle('health:check', (_event, groupId?: string) =>
    sidecar.call<HealthCheckResponse>('health.check', { groupId }, 120_000)
  );

  ipcMain.handle(
    'sftp:list',
    (_event, groupId: string, path: string) =>
      sidecar.call<ListResponse>('sftp.list', { groupId, path }, 60_000)
  );
  ipcMain.handle(
    'sftp:download',
    (
      _event,
      groupId: string,
      remotePath: string,
      localPath: string,
      transferId?: string
    ) =>
      sidecar.call<TransferResult>(
        'sftp.download',
        { groupId, remotePath, localPath, transferId },
        0
      )
  );
  ipcMain.handle(
    'sftp:upload',
    (
      _event,
      groupId: string,
      localPath: string,
      remotePath: string,
      transferId?: string
    ) =>
      sidecar.call<TransferResult>(
        'sftp.upload',
        { groupId, localPath, remotePath, transferId },
        0
      )
  );
  ipcMain.handle(
    'sftp:hostkey-probe',
    (_event, groupId: string, endpointId: string) =>
      sidecar.call<HostKeyProbeResult>(
        'hostkey.probe',
        { groupId, endpointId },
        60_000
      )
  );
  ipcMain.handle('transfer:cancel', (_event, transferId: string) =>
    sidecar.call<{ cancelled: boolean }>('transfer.cancel', { transferId })
  );

  ipcMain.handle(
    'dialog:download-path',
    async (_event, suggestedName: string) => {
      const safeName = basename(suggestedName || 'download');
      const options = {
        title: '选择保存位置',
        defaultPath: join(app.getPath('downloads'), safeName),
      };
      const result = mainWindow
        ? await dialog.showSaveDialog(mainWindow, options)
        : await dialog.showSaveDialog(options);
      return result.canceled ? null : result.filePath ?? null;
    }
  );
  ipcMain.handle('dialog:upload-file', async () => {
    const options: OpenDialogOptions = {
      title: '选择要上传的文件',
      properties: ['openFile'],
    };
    const result = mainWindow
      ? await dialog.showOpenDialog(mainWindow, options)
      : await dialog.showOpenDialog(options);
    return result.canceled ? null : result.filePaths[0] ?? null;
  });
}

sidecar.on('state', (state: SidecarState) => {
  broadcast('sidecar:state', state);
  if (state.status === 'ready') {
    void configureSidecar();
  }
});
sidecar.on('notification', (event: SidecarNotification) => {
  broadcast('sidecar:event', event);
});
sidecar.on('log', (entry: SidecarLogEntry) => {
  broadcast('sidecar:log', entry);
  const method = entry.level === 'error' ? 'error' : 'log';
  console[method](`[sidecar] ${entry.message}`);
});

app.whenReady().then(async () => {
  await configStore.init();

  // macOS 的系统菜单栏不在窗口内，保留它以便 Cmd+Q 等快捷键生效。
  if (process.platform !== 'darwin') {
    Menu.setApplicationMenu(null);
  }

  registerIpc();
  createWindow();
  void sidecar.start();

  app.on('activate', () => {
    if (BrowserWindow.getAllWindows().length === 0) {
      createWindow();
    }
  });
});

app.on('window-all-closed', () => {
  if (process.platform !== 'darwin') {
    app.quit();
  }
});

app.on('before-quit', (event) => {
  if (quitting) return;
  event.preventDefault();
  quitting = true;
  void sidecar.stop().finally(() => {
    app.quit();
  });
});
