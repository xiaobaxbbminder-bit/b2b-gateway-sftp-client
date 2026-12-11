<script setup lang="ts">
import { computed, onMounted, ref } from 'vue';
import type {
  CredentialInput,
  EndpointGroupConfig,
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
  return group.endpoints.map((endpoint) => {
    const runtime = status?.endpoints.find(
      (item) => item.endpointId === endpoint.id
    );
    return {
      ...endpoint,
      state: runtime?.state ?? 'UNKNOWN',
      latencyMs: runtime?.latencyMs ?? 0,
      lastError: runtime?.lastError ?? null,
    };
  });
});

const activeEndpoint = computed(() => {
  const activeId = store.selectedConnection?.activeEndpointId;
  return endpointRows.value.find((endpoint) => endpoint.id === activeId) ?? null;
});

const breadcrumbs = computed(() => {
  const path = store.selectedPath;
  if (!path || path === '/') return [{ name: '/', path: '/' }];

  const parts = path.split('/').filter(Boolean);
  const result = [{ name: '/', path: '/' }];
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

const selectedGroupId = computed(() => store.selectedGroup?.id ?? '');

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

async function deleteGroup() {
  const group = store.selectedGroup;
  if (!group) return;
  const confirmed = window.confirm(
    `确定删除端点组「${group.name}」吗？相关凭据会保留在本地，但不会再使用。`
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

function fileIcon(entry: RemoteEntry): string {
  if (entry.type === 'directory') return '▸';
  if (entry.type === 'symlink') return '↗';
  return '·';
}

function clearFinishedTransfers() {
  store.transfers = store.transfers.filter(
    (transfer) => transfer.status === 'running'
  );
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

        <button
          v-for="group in store.groups"
          :key="group.id"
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
          <section class="group-hero">
            <div class="group-hero-copy">
              <div class="group-title-row">
                <h2>{{ store.selectedGroup.name }}</h2>
                <span
                  class="connection-badge"
                  :class="selectedGroupConnections ? 'connected' : 'offline'"
                >
                  {{ selectedGroupConnections ? '已连接' : '未连接' }}
                </span>
              </div>
              <p v-if="activeEndpoint">
                当前端点：
                <strong>{{ activeEndpoint.label }}</strong>
                <span class="mono">
                  {{ activeEndpoint.username }}@{{ activeEndpoint.host }}:{{
                    activeEndpoint.port
                  }}
                </span>
                <span class="latency">{{ activeEndpoint.latencyMs }} ms</span>
              </p>
              <p v-else>
                尚未建立连接。连接后这里会显示当前活动端点；故障时会自动按优先级切换到下一个健康端点。
              </p>
            </div>
            <div class="group-hero-actions">
              <button
                v-if="store.selectedConnection?.preferredEndpointId"
                class="button ghost small"
                type="button"
                :disabled="store.busy"
                @click="store.connect()"
              >
                恢复自动切换
              </button>
              <button
                class="button ghost small"
                type="button"
                :disabled="store.busy"
                @click="store.refreshStatus(selectedGroupId)"
              >
                刷新状态
              </button>
              <button
                class="button ghost small danger-text"
                type="button"
                :disabled="store.busy"
                @click="deleteGroup"
              >
                删除组
              </button>
            </div>
          </section>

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

          <section class="panel file-panel">
            <div class="panel-head file-head">
              <div class="breadcrumb">
                <button
                  v-for="crumb in breadcrumbs"
                  :key="crumb.path"
                  class="crumb"
                  type="button"
                  @click="store.refreshFiles(crumb.path)"
                >
                  {{ crumb.name }}
                </button>
              </div>
              <div class="toolbar-actions">
                <button
                  class="button ghost small"
                  type="button"
                  :disabled="store.selectedPath === '/'"
                  @click="store.goUp()"
                >
                  上一级
                </button>
                <button
                  class="button ghost small"
                  type="button"
                  :disabled="store.loadingFiles"
                  @click="store.refreshFiles()"
                >
                  刷新
                </button>
                <button
                  class="button primary small"
                  type="button"
                  :disabled="!selectedGroupConnections || store.busy"
                  @click="store.upload()"
                >
                  上传文件
                </button>
              </div>
            </div>

            <div v-if="!selectedGroupConnections" class="file-placeholder">
              连接后可以浏览远端目录。
            </div>
            <div v-else-if="store.loadingFiles" class="file-placeholder">
              正在读取目录…
            </div>
            <div v-else-if="store.selectedEntries.length === 0" class="file-placeholder">
              当前目录为空。
            </div>
            <div v-else class="file-table">
              <div class="file-row file-header">
                <span>名称</span>
                <span>大小</span>
                <span>修改时间</span>
                <span>权限</span>
                <span></span>
              </div>
              <div
                v-for="entry in store.selectedEntries"
                :key="entry.path"
                class="file-row"
              >
                <button
                  class="file-name"
                  :class="{ directory: entry.type === 'directory' }"
                  type="button"
                  @click="store.openEntry(entry)"
                >
                  <span class="file-icon">{{ fileIcon(entry) }}</span>
                  <span>{{ entry.name }}</span>
                </button>
                <span>{{ entry.type === 'directory' ? '—' : formatSize(entry.size) }}</span>
                <span>{{ formatDate(entry.modifiedAt) }}</span>
                <span class="mono">{{ entry.permissions ?? '—' }}</span>
                <span class="file-actions">
                  <button
                    v-if="entry.type !== 'directory'"
                    class="link-button"
                    type="button"
                    :disabled="store.busy"
                    @click="store.download(entry)"
                  >
                    下载
                  </button>
                </span>
              </div>
            </div>
          </section>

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
