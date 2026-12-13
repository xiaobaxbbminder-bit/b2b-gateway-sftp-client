import {
  app,
  BrowserWindow,
  dialog,
  ipcMain,
  Menu,
  type OpenDialogOptions,
} from 'electron';
import { access, lstat, readdir } from 'node:fs/promises';
import { basename, dirname, join, resolve, sep } from 'node:path';
import type {
  AppInfo,
  ConnectionInfo,
  ConnectionStatus,
  ExistsResponse,
  HealthCheckResponse,
  HostKeyProbeResult,
  ListResponse,
  LocalEntry,
  LocalListResponse,
  OverwriteChoice,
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

  ipcMain.handle('local:home', () => app.getPath('home'));

  ipcMain.handle(
    'local:list',
    async (_event, requestedPath: string): Promise<LocalListResponse> => {
      const target = resolve(requestedPath || app.getPath('home'));
      const dirents = await readdir(target, { withFileTypes: true });
      const entries: LocalEntry[] = [];

      for (const dirent of dirents) {
        const entryPath = join(target, dirent.name);
        try {
          const stats = await lstat(entryPath);
          const type = stats.isDirectory()
            ? 'directory'
            : stats.isSymbolicLink()
              ? 'symlink'
              : 'file';
          entries.push({
            name: dirent.name,
            path: entryPath,
            type,
            size: stats.size,
            modifiedAt: stats.mtime.toISOString(),
          });
        } catch {
          // 无权限或文件刚被删除时跳过该项
        }
      }

      entries.sort((first, second) => {
        const firstDir = first.type === 'directory' ? 0 : 1;
        const secondDir = second.type === 'directory' ? 0 : 1;
        return (
          firstDir - secondDir ||
          first.name.localeCompare(second.name, 'zh-CN', { sensitivity: 'base' })
        );
      });

      return { path: target, parent: dirname(target), separator: sep, entries };
    }
  );

  ipcMain.handle(
    'local:choose-directory',
    async (_event, currentPath?: string) => {
      const options: OpenDialogOptions = {
        title: '选择本地目录',
        defaultPath: currentPath || app.getPath('home'),
        properties: ['openDirectory'],
      };
      const result = mainWindow
        ? await dialog.showOpenDialog(mainWindow, options)
        : await dialog.showOpenDialog(options);
      return result.canceled ? null : result.filePaths[0] ?? null;
    }
  );

  ipcMain.handle('local:exists', async (_event, path: string) => {
    if (!path) return false;
    try {
      await access(path);
      return true;
    } catch {
      return false;
    }
  });

  ipcMain.handle(
    'remote:exists',
    (_event, groupId: string, path: string) =>
      sidecar.call<ExistsResponse>('sftp.exists', { groupId, path }, 30_000)
  );

  ipcMain.handle(
    'dialog:overwrite',
    async (_event, fileName: string): Promise<OverwriteChoice> => {
      const options = {
        type: 'warning' as const,
        title: '目标文件已存在',
        message: `目标位置已存在文件「${fileName}」`,
        detail: '请选择覆盖、跳过，或取消本次传输。',
        buttons: ['覆盖', '跳过', '取消'],
        defaultId: 1,
        cancelId: 2,
        noLink: true,
      };
      const result = mainWindow
        ? await dialog.showMessageBox(mainWindow, options)
        : await dialog.showMessageBox(options);
      if (result.response === 0) return 'overwrite';
      if (result.response === 1) return 'skip';
      return 'cancel';
    }
  );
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
