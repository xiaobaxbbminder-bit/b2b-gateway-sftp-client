<script setup lang="ts">
import { computed, onMounted, ref } from 'vue';
import {
  Download,
  FolderOpened,
  HomeFilled,
  Refresh,
  Top,
  Upload,
} from '@element-plus/icons-vue';
import type {
  CredentialInput,
  EndpointGroupConfig,
  LocalEntry,
  RemoteEntry,
} from '@shared/types';
import { useAppStore } from './stores/app';
import GroupEditor from './components/GroupEditor.vue';

const store = useAppStore();
const editorOpen = ref(false);
const editingGroup = ref<EndpointGroupConfig | null>(null);
const editorError = ref('');

onMounted(() => {
  void store.init();
});

const sidecarStatusLabel = computed(() => {
  const labels: Record<string, string> = {
    stopped: '未启动',
    starting: '启动中',
    ready: '运行中',
    error: '启动失败',
    restarting: '重启中',
  };
  return labels[store.sidecar.status] ?? store.sidecar.status;
});

const endpointRows = computed(() => {
  const group = store.selectedGroup;
  if (!group) return [];
  const status = store.selectedConnection;
  const manuallyDisconnected = Boolean(
    store.manuallyDisconnected[group.id]
  );

  return group.endpoints.map((endpoint) => {
    const runtime = status?.endpoints.find(
      (item) => item.endpointId === endpoint.id
    );
    return {
      ...endpoint,
      state: manuallyDisconnected
        ? 'DISCONNECTED'
        : runtime?.state ?? 'UNKNOWN',
      latencyMs: manuallyDisconnected ? 0 : runtime?.latencyMs ?? 0,
      lastError: manuallyDisconnected ? null : runtime?.lastError ?? null,
    };
  });
});

const breadcrumbs = computed(() => {
  const path = store.selectedPath;
  if (!path || path === '/') return [{ name: '根', path: '/' }];

  const parts = path.split('/').filter(Boolean);
  const result = [{ name: '根', path: '/' }];
  let current = '';
  for (const part of parts) {
    current += `/${part}`;
    result.push({ name: part, path: current });
  }
  return result;
});

const selectedGroupConnections = computed(
  () => store.selectedConnection?.connected ?? false
);

const savedGroupIds = computed(() => store.groups.map((group) => group.id));
const savedEndpointIds = computed(() =>
  store.groups.flatMap((group) => group.endpoints.map((endpoint) => endpoint.id))
);

function openEditor(group: EndpointGroupConfig | null = null) {
  editingGroup.value = group;
  editorError.value = '';
  editorOpen.value = true;
}

async function saveGroup(payload: {
  group: EndpointGroupConfig;
  credentials: CredentialInput[];
}) {
  try {
    await store.saveGroup(payload.group, payload.credentials);
    editorOpen.value = false;
  } catch (error) {
    editorError.value =
      error instanceof Error ? error.message : String(error);
  }
}

async function deleteGroup(group: EndpointGroupConfig) {
  const confirmed = window.confirm(
    `确定删除端点组「${group.name}」吗？相关凭据也会被清理。`
  );
  if (!confirmed) return;
  try {
    await store.deleteGroup(group.id);
  } catch {
    // 错误已经写入 store
  }
}

function stateLabel(state: string): string {
  const labels: Record<string, string> = {
    UNKNOWN: '未知',
    HEALTHY: '健康',
    PROBING: '探测中',
    COOLDOWN: '冷却中',
    UNHEALTHY: '不可用',
    DISCONNECTED: '未连接',
  };
  return labels[state] ?? state;
}

function stateClass(state: string): string {
  return `state-${state.toLowerCase()}`;
}

function groupState(groupId: string): string {
  const status = store.connectionStates[groupId];
  if (status?.connected) return 'ready';
  const failed = status?.endpoints.some(
    (endpoint) => endpoint.state === 'UNHEALTHY'
  );
  return failed ? 'error' : 'offline';
}

function formatSize(size: number): string {
  if (!Number.isFinite(size) || size <= 0) return '—';
  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
  let value = size;
  let unit = 0;
  while (value >= 1024 && unit < units.length - 1) {
    value /= 1024;
    unit++;
  }
  return `${value.toFixed(unit === 0 ? 0 : 1)} ${units[unit]}`;
}

function formatDate(value: string | null): string {
  if (!value) return '—';
  return new Date(value).toLocaleString('zh-CN', { hour12: false });
}

function transferPercent(item: {
  bytes: number;
  total: number;
  status: string;
}): number {
  if (item.status === 'completed') return 100;
  if (!item.total) return 0;
  return Math.min(100, Math.round((item.bytes / item.total) * 100));
}

function fileIcon(entry: LocalEntry | RemoteEntry): string {
  if (entry.type === 'directory') return '▸';
  if (entry.type === 'symlink') return '↗';
  return '·';
}

function clearFinishedTransfers() {
  store.transfers = store.transfers.filter(
    (transfer) => transfer.status === 'running'
  );
}

// ---------------------------------------------------------------------------
// 双栏布局与拖拽
// ---------------------------------------------------------------------------

const initialSplitSize = ref('50%');
const hoveredFolder = ref<string | null>(null);

try {
  const savedRatio = Number(localStorage.getItem('pane-ratio'));
  if (savedRatio >= 30 && savedRatio <= 70) {
    initialSplitSize.value = `${savedRatio}%`;
  }
} catch {
  // localStorage 不可用时使用默认比例
}

function onSplitterResizeEnd(_index: number, sizes: number[]) {
  const ratio = sizes?.[0];
  if (!Number.isFinite(ratio) || ratio < 30 || ratio > 70) return;
  try {
    localStorage.setItem('pane-ratio', String(Math.round(ratio)));
  } catch {
    // 忽略存储失败
  }
}

const localBreadcrumbs = computed(() => {
  const path = store.localPath;
  const separator = store.localSeparator || '/';
  if (!path) return [];

  if (separator === '\\') {
    const parts = path.split('\\');
    if (parts[0] === '' && parts[1] === '') {
      const root = `\\\\${parts[2] ?? ''}\\${parts[3] ?? ''}`;
      const crumbs = [{ name: root, path: root }];
      let current = root;
      for (let index = 4; index < parts.length; index++) {
        if (!parts[index]) continue;
        current = `${current}\\${parts[index]}`;
        crumbs.push({ name: parts[index], path: current });
      }
      return crumbs;
    }

    const root = `${parts[0]}\\`;
    const crumbs = [{ name: parts[0], path: root }];
    let current = root;
    for (let index = 1; index < parts.length; index++) {
      if (!parts[index]) continue;
      current = current.endsWith('\\')
        ? `${current}${parts[index]}`
        : `${current}\\${parts[index]}`;
      crumbs.push({ name: parts[index], path: current });
    }
    return crumbs;
  }

  if (path === '/') return [{ name: '根', path: '/' }];
  const crumbs = [{ name: '根', path: '/' }];
  let current = '';
  for (const part of path.split('/').filter(Boolean)) {
    current += `/${part}`;
    crumbs.push({ name: part, path: current });
  }
  return crumbs;
});

const localDropActive = computed(
  () => store.dragging?.source === 'remote'
);
const remoteDropActive = computed(
  () => store.dragging?.source === 'local' && selectedGroupConnections.value
);

function isSelected(side: 'local' | 'remote', path: string): boolean {
  const selection =
    side === 'local' ? store.localSelection : store.remoteSelection;
  return selection.includes(path);
}

function toggleSelection(
  side: 'local' | 'remote',
  path: string,
  additive: boolean
) {
  const selection =
    side === 'local' ? store.localSelection : store.remoteSelection;
  if (!additive) {
    store.setSelection(side, [path]);
    return;
  }
  store.setSelection(
    side,
    selection.includes(path)
      ? selection.filter((item) => item !== path)
      : [...selection, path]
  );
}

function localRowClass({ row }: { row: LocalEntry }): string {
  return [
    isSelected('local', row.path) ? 'selected' : '',
    row.type === 'directory' ? 'directory' : '',
    hoveredFolder.value === row.path ? 'drop-target' : '',
  ]
    .filter(Boolean)
    .join(' ');
}

function remoteRowClass({ row }: { row: RemoteEntry }): string {
  return [
    isSelected('remote', row.path) ? 'selected' : '',
    row.type === 'directory' ? 'directory' : '',
    hoveredFolder.value === row.path ? 'drop-target' : '',
  ]
    .filter(Boolean)
    .join(' ');
}

function onLocalRowClick(
  row: LocalEntry,
  _column: unknown,
  event: MouseEvent
) {
  onRowClick(event, 'local', row);
}

function onRemoteRowClick(
  row: RemoteEntry,
  _column: unknown,
  event: MouseEvent
) {
  onRowClick(event, 'remote', row);
}

function onLocalRowDblClick(row: LocalEntry) {
  onRowDoubleClick('local', row);
}

function onRemoteRowDblClick(row: RemoteEntry) {
  onRowDoubleClick('remote', row);
}

function onRowClick(
  event: MouseEvent,
  side: 'local' | 'remote',
  entry: LocalEntry | RemoteEntry
) {
  if (entry.type === 'directory') {
    if (side === 'local') void store.refreshLocal(entry.path);
    else void store.refreshFiles(entry.path);
    return;
  }
  toggleSelection(side, entry.path, event.ctrlKey || event.metaKey);
}

function onRowDoubleClick(
  side: 'local' | 'remote',
  entry: LocalEntry | RemoteEntry
) {
  if (entry.type === 'directory') return;
  if (side === 'local') {
    void store.uploadPaths([entry.path]);
  } else {
    void store.downloadPaths([entry.path]);
  }
}

function selectionFor(side: 'local' | 'remote'): string[] {
  return side === 'local' ? store.localSelection : store.remoteSelection;
}

function onDragStart(
  event: DragEvent,
  side: 'local' | 'remote',
  entry: any
) {
  if (entry.type === 'directory') {
    event.preventDefault();
    return;
  }

  let paths = selectionFor(side);
  if (!paths.includes(entry.path)) {
    paths = [entry.path];
    store.setSelection(side, paths);
  }

  const payload = { source: side, paths: [...paths] };
  store.dragging = payload;
  if (event.dataTransfer) {
    event.dataTransfer.effectAllowed = 'copy';
    event.dataTransfer.setData(
      'application/x-sftp-transfer',
      JSON.stringify(payload)
    );
  }
}

function onDragEnd() {
  store.dragging = null;
  hoveredFolder.value = null;
}

function onPaneDragOver(event: DragEvent, side: 'local' | 'remote') {
  if (!store.dragging || store.dragging.source === side) return;
  event.preventDefault();
  if (event.dataTransfer) event.dataTransfer.dropEffect = 'copy';
}

async function onPaneDrop(
  event: DragEvent,
  side: 'local' | 'remote',
  targetDir?: string
) {
  event.preventDefault();
  const payload = store.dragging;
  store.dragging = null;
  hoveredFolder.value = null;

  if (!payload) return;
  if (payload.source === 'local' && side === 'remote') {
    await store.uploadPaths(payload.paths, targetDir ?? store.selectedPath);
  } else if (payload.source === 'remote' && side === 'local') {
    await store.downloadPaths(payload.paths, targetDir ?? store.localPath);
  }
}

function onFolderDragOver(
  event: DragEvent,
  side: 'local' | 'remote',
  entry: any
) {
  if (entry.type !== 'directory') return;
  if (!store.dragging || store.dragging.source === side) return;
  event.preventDefault();
  event.stopPropagation();
  hoveredFolder.value = entry.path;
  if (event.dataTransfer) event.dataTransfer.dropEffect = 'copy';
}

function onFolderDrop(
  event: DragEvent,
  side: 'local' | 'remote',
  entry: any
) {
  if (entry.type !== 'directory') return;
  event.preventDefault();
  event.stopPropagation();
  void onPaneDrop(event, side, entry.path);
}
</script>

<template>
  <div class="app-shell">
    <aside class="sidebar">
      <div class="brand">
        <div class="brand-mark">SFTP</div>
        <div class="brand-text">
          <strong>B2B Gateway</strong>
          <span>SFTP Client</span>
        </div>
      </div>

      <div class="group-list">
        <div class="sidebar-section-head">
          <span>端点组</span>
          <button
            class="icon-button small"
            type="button"
            title="新建端点组"
            @click="openEditor(null)"
          >
            +
          </button>
        </div>

        <div
          v-for="group in store.groups"
          :key="group.id"
          class="group-row"
          :class="{ active: group.id === store.selectedGroupId }"
        >
          <button
            class="group-item"
            :class="{ active: group.id === store.selectedGroupId }"
            type="button"
            @click="store.selectGroup(group.id)"
          >
            <span
              class="status-dot"
              :class="`status-${groupState(group.id)}`"
            />
            <span class="group-item-main">
              <strong>{{ group.name }}</strong>
              <small>
                {{ group.endpoints.length }} 个端点 ·
                {{
                  store.connectionStates[group.id]?.connected
                    ? '已连接'
                    : '未连接'
                }}
              </small>
            </span>
          </button>

          <div class="group-actions">
            <button
              class="group-action"
              type="button"
              title="刷新状态"
              :disabled="store.busy"
              @click.stop="store.refreshStatus(group.id)"
            >
              ↻
            </button>
            <button
              class="group-action danger"
              type="button"
              title="删除端点组"
              :disabled="store.busy"
              @click.stop="deleteGroup(group)"
            >
              ✕
            </button>
          </div>
        </div>

        <button
          v-if="store.groups.length === 0"
          class="group-empty"
          type="button"
          @click="openEditor(null)"
        >
          新建第一个端点组
        </button>
      </div>

      <div class="sidebar-footer">
        <div class="sidecar-mini">
          <span class="status-dot" :class="`status-${store.sidecar.status}`" />
          <div>
            <strong>Java sidecar</strong>
            <span>{{ sidecarStatusLabel }} · v{{ store.sidecar.version ?? '—' }}</span>
          </div>
        </div>
        <button
          class="link-button"
          type="button"
          :disabled="store.busy"
          @click="store.restartSidecar()"
        >
          重启 sidecar
        </button>
        <p>Java {{ store.sidecar.javaVersion ?? '21' }} · Apache MINA SSHD</p>
      </div>
    </aside>

    <div class="content">
      <header class="topbar">
        <div>
          <p class="eyebrow">B2B Gateway / 自动故障转移</p>
          <h1>{{ store.selectedGroup?.name ?? 'SFTP 端点管理' }}</h1>
        </div>
        <div class="topbar-actions">
          <span
            class="status-pill"
            :class="`status-${store.sidecar.status}`"
          >
            <span class="status-dot" />
            {{ sidecarStatusLabel }}
          </span>
          <button
            v-if="store.selectedGroup && store.selectedConnection?.preferredEndpointId"
            class="button ghost"
            type="button"
            :disabled="store.busy"
            @click="store.connect()"
          >
            恢复自动切换
          </button>
          <button
            v-if="store.selectedGroup"
            class="button ghost"
            type="button"
            :disabled="store.busy"
            @click="store.checkHealth()"
          >
            健康检查
          </button>
          <button
            v-if="store.selectedGroup"
            class="button ghost"
            type="button"
            :disabled="store.busy"
            @click="openEditor(store.selectedGroup)"
          >
            编辑配置
          </button>
          <button
            v-if="store.selectedGroup"
            class="button"
            :class="selectedGroupConnections ? 'ghost' : 'primary'"
            type="button"
            :disabled="store.busy || !store.sidecarReady"
            @click="
              selectedGroupConnections
                ? store.disconnect()
                : store.connect()
            "
          >
            {{
              store.busy
                ? '处理中…'
                : selectedGroupConnections
                  ? '断开'
                  : '连接'
            }}
          </button>
        </div>
      </header>

      <main class="main">
        <div v-if="store.error" class="error-banner">
          <span>{{ store.error }}</span>
          <button class="link-button" type="button" @click="store.error = ''">
            关闭
          </button>
        </div>

        <div v-if="store.secretStatus?.warning" class="warning-banner">
          {{ store.secretStatus.warning }}
        </div>

        <section v-if="!store.selectedGroup" class="empty-state">
          <div class="empty-orbit">
            <span>SFTP</span>
          </div>
          <h2>先配置一组 SFTP 端点</h2>
          <p>
            把同一服务商提供的多个 SFTP 服务器放进一个端点组，客户端会在主节点不可用时按优先级自动切换。
          </p>
          <button class="button primary" type="button" @click="openEditor(null)">
            新建端点组
          </button>
        </section>

        <template v-else>
          <section class="endpoint-chips">
            <article
              v-for="endpoint in endpointRows"
              :key="endpoint.id"
              class="endpoint-chip"
              :class="{
                active: endpoint.id === store.selectedConnection?.activeEndpointId,
                disabled: !endpoint.enabled,
              }"
            >
              <span class="chip-top">
                <span class="status-dot" :class="stateClass(endpoint.state)" />
                <strong>{{ endpoint.label }}</strong>
                <span class="chip-state" :class="stateClass(endpoint.state)">
                  {{ stateLabel(endpoint.state) }}
                </span>
              </span>
              <span class="chip-host mono">
                {{ endpoint.host }}:{{ endpoint.port }}
              </span>
              <span class="chip-meta">
                <span>优先级 {{ endpoint.priority }}</span>
                <span v-if="endpoint.latencyMs">{{ endpoint.latencyMs }} ms</span>
                <span v-if="endpoint.lastError" class="chip-error" :title="endpoint.lastError">
                  有错误
                </span>
                <span
                  v-if="store.selectedConnection?.preferredEndpointId === endpoint.id"
                  class="chip-pinned"
                >
                  已固定
                </span>
                <button
                  v-else-if="
                    endpoint.enabled &&
                    endpoint.id !== store.selectedConnection?.activeEndpointId
                  "
                  class="chip-action"
                  type="button"
                  :disabled="store.busy"
                  @click="store.switchEndpoint(endpoint.id)"
                >
                  {{ selectedGroupConnections ? '切换' : '连接到此端点' }}
                </button>
              </span>
            </article>
          </section>

          <el-splitter
            class="panes"
            @resize-end="onSplitterResizeEnd"
          >
            <el-splitter-panel
              :size="initialSplitSize"
              min="30%"
              max="70%"
              class="pane-wrap"
            >
              <section
                class="panel pane local-pane"
                :class="{ 'drop-active': localDropActive }"
                @dragover="onPaneDragOver($event, 'local')"
                @drop="onPaneDrop($event, 'local')"
              >
                <header class="pane-head">
                  <div class="pane-title">
                    <span class="pane-name">本地</span>
                    <span class="pane-count">
                      {{ store.localEntries.length }} 项
                    </span>
                  </div>
                  <div class="pane-actions">
                    <el-button
                      text
                      size="small"
                      :icon="HomeFilled"
                      @click="store.goLocalHome()"
                    >
                      主目录
                    </el-button>
                    <el-button
                      text
                      size="small"
                      :icon="FolderOpened"
                      @click="store.chooseLocalDirectory()"
                    >
                      选择目录
                    </el-button>
                    <el-button
                      text
                      size="small"
                      :icon="Refresh"
                      :disabled="store.localLoading"
                      @click="store.refreshLocal()"
                    >
                      刷新
                    </el-button>
                    <el-button
                      v-if="store.localSelection.length"
                      type="primary"
                      size="small"
                      :icon="Upload"
                      :disabled="!selectedGroupConnections"
                      @click="store.uploadPaths(store.localSelection)"
                    >
                      上传选中 {{ store.localSelection.length }}
                    </el-button>
                  </div>
                </header>

                <div class="pane-path">
                  <el-button
                    text
                    size="small"
                    :icon="Top"
                    :disabled="
                      !store.localParent ||
                      store.localPath === store.localParent
                    "
                    @click="store.goLocalUp()"
                  >
                    上一级
                  </el-button>
                  <el-breadcrumb separator="/">
                    <el-breadcrumb-item
                      v-for="crumb in localBreadcrumbs"
                      :key="crumb.path"
                    >
                      <span
                        class="crumb-link"
                        @click="store.refreshLocal(crumb.path)"
                      >
                        {{ crumb.name }}
                      </span>
                    </el-breadcrumb-item>
                  </el-breadcrumb>
                </div>

                <div v-if="store.localLoading" class="pane-empty">
                  <el-empty description="正在读取本地目录…" :image-size="52" />
                </div>
                <div v-else-if="store.localError" class="pane-message error">
                  {{ store.localError }}
                </div>
                <div
                  v-else-if="store.localEntries.length === 0"
                  class="pane-empty"
                >
                  <el-empty description="当前本地目录为空" :image-size="52" />
                </div>
                <div v-else class="pane-table">
                  <el-table
                    :data="store.localEntries"
                    height="100%"
                    size="small"
                    row-key="path"
                    :row-class-name="localRowClass"
                    @row-click="onLocalRowClick"
                    @row-dblclick="onLocalRowDblClick"
                  >
                    <el-table-column label="名称" min-width="160">
                      <template #default="{ row }">
                        <span
                          class="file-name"
                          :class="{ directory: row.type === 'directory' }"
                          :draggable="row.type !== 'directory'"
                          :title="
                            row.type === 'directory'
                              ? '双击进入目录'
                              : '拖到右侧上传，双击上传'
                          "
                          @dragstart="onDragStart($event, 'local', row)"
                          @dragend="onDragEnd"
                          @dragover="onFolderDragOver($event, 'local', row)"
                          @drop="onFolderDrop($event, 'local', row)"
                          @dragleave="hoveredFolder = null"
                        >
                          <span class="file-icon">{{ fileIcon(row as LocalEntry) }}</span>
                          <span>{{ row.name }}</span>
                        </span>
                      </template>
                    </el-table-column>
                    <el-table-column label="大小" width="80">
                      <template #default="{ row }">
                        {{
                          row.type === 'directory' ? '—' : formatSize(row.size)
                        }}
                      </template>
                    </el-table-column>
                    <el-table-column label="修改时间" width="140">
                      <template #default="{ row }">
                        {{ formatDate(row.modifiedAt) }}
                      </template>
                    </el-table-column>
                  </el-table>
                </div>

                <div v-if="localDropActive" class="pane-drop-hint">
                  松开以下载到本地
                </div>
              </section>
            </el-splitter-panel>

            <el-splitter-panel class="pane-wrap">
              <section
                class="panel pane remote-pane"
                :class="{ 'drop-active': remoteDropActive }"
                @dragover="onPaneDragOver($event, 'remote')"
                @drop="onPaneDrop($event, 'remote')"
              >
                <header class="pane-head">
                  <div class="pane-title">
                    <span class="pane-name">远程</span>
                    <span class="pane-count">
                      {{ store.selectedGroup?.name ?? '未选择端点组' }}
                    </span>
                  </div>
                  <div class="pane-actions">
                    <el-button
                      text
                      size="small"
                      :icon="Top"
                      :disabled="store.selectedPath === '/'"
                      @click="store.goUp()"
                    >
                      上一级
                    </el-button>
                    <el-button
                      text
                      size="small"
                      :icon="Refresh"
                      :disabled="
                        store.loadingFiles || !selectedGroupConnections
                      "
                      @click="store.refreshFiles()"
                    >
                      刷新
                    </el-button>
                    <el-button
                      v-if="store.remoteSelection.length"
                      type="primary"
                      size="small"
                      :icon="Download"
                      :disabled="!selectedGroupConnections"
                      @click="store.downloadPaths(store.remoteSelection)"
                    >
                      下载选中 {{ store.remoteSelection.length }}
                    </el-button>
                  </div>
                </header>

                <div class="pane-path">
                  <el-breadcrumb separator="/">
                    <el-breadcrumb-item
                      v-for="crumb in breadcrumbs"
                      :key="crumb.path"
                    >
                      <span
                        class="crumb-link"
                        @click="store.refreshFiles(crumb.path)"
                      >
                        {{ crumb.name }}
                      </span>
                    </el-breadcrumb-item>
                  </el-breadcrumb>
                </div>

                <div v-if="!selectedGroupConnections" class="pane-empty">
                  <el-empty
                    description="连接后可以浏览远端目录"
                    :image-size="52"
                  />
                </div>
                <div v-else-if="store.loadingFiles" class="pane-empty">
                  <el-empty description="正在读取目录…" :image-size="52" />
                </div>
                <div
                  v-else-if="store.selectedEntries.length === 0"
                  class="pane-empty"
                >
                  <el-empty description="当前远程目录为空" :image-size="52" />
                </div>
                <div v-else class="pane-table">
                  <el-table
                    :data="store.selectedEntries"
                    height="100%"
                    size="small"
                    row-key="path"
                    :row-class-name="remoteRowClass"
                    @row-click="onRemoteRowClick"
                    @row-dblclick="onRemoteRowDblClick"
                  >
                    <el-table-column label="名称" min-width="150">
                      <template #default="{ row }">
                        <span
                          class="file-name"
                          :class="{ directory: row.type === 'directory' }"
                          :draggable="row.type !== 'directory'"
                          :title="
                            row.type === 'directory'
                              ? '双击进入目录'
                              : '拖到左侧下载，双击下载'
                          "
                          @dragstart="onDragStart($event, 'remote', row)"
                          @dragend="onDragEnd"
                          @dragover="onFolderDragOver($event, 'remote', row)"
                          @drop="onFolderDrop($event, 'remote', row)"
                          @dragleave="hoveredFolder = null"
                        >
                          <span class="file-icon">{{ fileIcon(row as RemoteEntry) }}</span>
                          <span>{{ row.name }}</span>
                        </span>
                      </template>
                    </el-table-column>
                    <el-table-column label="大小" width="70">
                      <template #default="{ row }">
                        {{
                          row.type === 'directory' ? '—' : formatSize(row.size)
                        }}
                      </template>
                    </el-table-column>
                    <el-table-column label="修改时间" width="140">
                      <template #default="{ row }">
                        {{ formatDate(row.modifiedAt) }}
                      </template>
                    </el-table-column>
                    <el-table-column width="58" align="right">
                      <template #default="{ row }">
                        <el-button
                          v-if="row.type !== 'directory'"
                          link
                          type="primary"
                          size="small"
                          @click.stop="store.download(row as RemoteEntry)"
                        >
                          下载
                        </el-button>
                      </template>
                    </el-table-column>
                  </el-table>
                </div>

                <div v-if="remoteDropActive" class="pane-drop-hint">
                  松开以上传到远程
                </div>
              </section>
            </el-splitter-panel>
          </el-splitter>

          <div class="lower-grid">
            <section class="panel">
              <div class="panel-head">
                <h2>传输队列</h2>
                <button
                  v-if="store.transfers.some((item) => item.status !== 'running')"
                  class="link-button"
                  type="button"
                  @click="clearFinishedTransfers"
                >
                  清空已完成
                </button>
              </div>

              <ul v-if="store.transfers.length" class="transfer-list">
                <li v-for="transfer in store.transfers" :key="transfer.id">
                  <div class="transfer-head">
                    <span class="transfer-direction">
                      {{ transfer.direction === 'upload' ? '↑' : '↓' }}
                    </span>
                    <span class="transfer-name">
                      {{ transfer.direction === 'upload' ? transfer.remotePath : transfer.remotePath }}
                    </span>
                    <span
                      class="transfer-status"
                      :class="transfer.status"
                    >
                      {{
                        transfer.status === 'running'
                          ? '进行中'
                          : transfer.status === 'completed'
                            ? '已完成'
                            : '失败'
                      }}
                    </span>
                  </div>
                  <div class="progress-track">
                    <div
                      class="progress-fill"
                      :class="transfer.status"
                      :style="{ width: `${transferPercent(transfer)}%` }"
                    />
                  </div>
                  <div class="transfer-meta">
                    <span>{{ formatSize(transfer.bytes) }} / {{ formatSize(transfer.total) }}</span>
                    <span v-if="transfer.error" class="chip-error">{{ transfer.error }}</span>
                    <button
                      v-else-if="transfer.status === 'running'"
                      class="link-button"
                      type="button"
                      @click="store.cancelTransfer(transfer.id)"
                    >
                      取消
                    </button>
                  </div>
                </li>
              </ul>
              <p v-else class="empty">暂无传输任务</p>
            </section>

            <section class="panel">
              <div class="panel-head">
                <h2>运行事件</h2>
                <span class="panel-hint">最近 {{ store.events.length }} 条</span>
              </div>
              <ul v-if="store.events.length" class="timeline-list">
                <li v-for="event in store.events.slice(0, 30)" :key="event.id">
                  <time>{{ new Date(event.time).toLocaleTimeString('zh-CN', { hour12: false }) }}</time>
                  <span class="event-method" :class="event.level">{{ event.method }}</span>
                  <span class="event-detail">{{ event.detail }}</span>
                </li>
              </ul>
              <p v-else class="empty">暂无事件</p>
            </section>
          </div>
        </template>
      </main>
    </div>

    <GroupEditor
      :open="editorOpen"
      :group="editingGroup"
      :saved-group-ids="savedGroupIds"
      :saved-endpoint-ids="savedEndpointIds"
      :saving="store.busy"
      :save-error="editorError"
      @close="editorOpen = false"
      @save="saveGroup"
    />
  </div>
</template>
