<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import type {
  CredentialInput,
  EndpointConfig,
  EndpointGroupConfig,
} from '@shared/types';

interface EndpointForm extends EndpointConfig {
  password: string;
  privateKey: string;
  privateKeyPassphrase: string;
}

interface GroupForm {
  id: string;
  name: string;
  intervalSec: number;
  timeoutSec: number;
  probePath: string;
  writeProbe: boolean;
  maxAttempts: number;
  cooldownSec: number;
  failbackSec: number;
  minDwellSec: number;
  endpoints: EndpointForm[];
}

const props = defineProps<{
  open: boolean;
  group: EndpointGroupConfig | null;
  savedGroupIds: string[];
  savedEndpointIds: string[];
  saving: boolean;
  saveError: string;
}>();

const emit = defineEmits<{
  close: [];
  save: [
    payload: { group: EndpointGroupConfig; credentials: CredentialInput[] },
  ];
}>();

const form = reactive<GroupForm>(emptyForm());
const error = ref('');
const probing = ref<string | null>(null);

const isEditing = computed(() => Boolean(props.group));
const canProbeSaved = computed(
  () =>
    Boolean(props.group) &&
    props.savedGroupIds.includes(props.group!.id)
);

watch(
  () => [props.open, props.group] as const,
  ([open]) => {
    if (!open) return;
    Object.assign(form, props.group ? formFromGroup(props.group) : emptyForm());
    error.value = '';
    probing.value = null;
  },
  { immediate: true }
);

function newId(): string {
  if (typeof crypto !== 'undefined' && 'randomUUID' in crypto) {
    return crypto.randomUUID();
  }
  return `id-${Date.now()}-${Math.random().toString(16).slice(2)}`;
}

function emptyEndpoint(priority = 10): EndpointForm {
  return {
    id: newId(),
    label: '',
    host: '',
    port: 22,
    username: '',
    authType: 'password',
    hostKeyFingerprint: '',
    priority,
    enabled: true,
    hasCredential: false,
    password: '',
    privateKey: '',
    privateKeyPassphrase: '',
  };
}

function emptyForm(): GroupForm {
  return {
    id: newId(),
    name: '',
    intervalSec: 30,
    timeoutSec: 10,
    probePath: '/',
    writeProbe: false,
    maxAttempts: 3,
    cooldownSec: 30,
    failbackSec: 300,
    minDwellSec: 300,
    endpoints: [emptyEndpoint(10)],
  };
}

function formFromGroup(group: EndpointGroupConfig): GroupForm {
  return {
    id: group.id,
    name: group.name,
    intervalSec: Math.max(1, Math.round(group.healthCheck.intervalMs / 1000)),
    timeoutSec: Math.max(1, Math.round(group.healthCheck.timeoutMs / 1000)),
    probePath: group.healthCheck.probePath || '/',
    writeProbe: group.healthCheck.writeProbe,
    maxAttempts: group.failover.maxAttempts,
    cooldownSec: Math.max(1, Math.round(group.failover.cooldownMs / 1000)),
    failbackSec: Math.max(1, Math.round(group.failover.failbackAfterMs / 1000)),
    minDwellSec: Math.max(1, Math.round(group.failover.minDwellMs / 1000)),
    endpoints: group.endpoints.map((endpoint, index) => ({
      ...endpoint,
      priority: endpoint.priority ?? (index + 1) * 10,
      password: '',
      privateKey: '',
      privateKeyPassphrase: '',
    })),
  };
}

function addEndpoint() {
  form.endpoints.push(emptyEndpoint((form.endpoints.length + 1) * 10));
}

function removeEndpoint(index: number) {
  form.endpoints.splice(index, 1);
}

async function probeFingerprint(endpoint: EndpointForm) {
  if (!props.group || !canProbeSaved.value) {
    error.value = '请先保存端点组，再探测 Host Key 指纹';
    return;
  }
  if (!props.savedEndpointIds.includes(endpoint.id)) {
    error.value = '请先保存该端点，再探测 Host Key 指纹';
    return;
  }

  probing.value = endpoint.id;
  error.value = '';
  try {
    const result = await window.api.probeHostKey(props.group.id, endpoint.id);
    endpoint.hostKeyFingerprint = result.fingerprint;
  } catch (probeError) {
    error.value =
      probeError instanceof Error ? probeError.message : String(probeError);
  } finally {
    probing.value = null;
  }
}

function submit() {
  error.value = '';
  if (!form.name.trim()) {
    error.value = '请填写端点组名称';
    return;
  }
  if (form.endpoints.length === 0) {
    error.value = '至少需要一个端点';
    return;
  }
  for (const endpoint of form.endpoints) {
    if (!endpoint.host.trim()) {
      error.value = `端点「${endpoint.label || '未命名'}」缺少主机地址`;
      return;
    }
    if (!endpoint.username.trim()) {
      error.value = `端点「${endpoint.label || '未命名'}」缺少用户名`;
      return;
    }
  }

  const credentials: CredentialInput[] = [];
  const endpoints: EndpointConfig[] = form.endpoints.map((endpoint) => {
    const {
      password,
      privateKey,
      privateKeyPassphrase,
      ...config
    } = endpoint;

    if (password || privateKey || privateKeyPassphrase) {
      credentials.push({
        endpointId: endpoint.id,
        authType: endpoint.authType,
        password: password || undefined,
        privateKey: privateKey || undefined,
        privateKeyPassphrase: privateKeyPassphrase || undefined,
      });
    }

    return {
      ...config,
      label: config.label.trim() || config.host.trim(),
      host: config.host.trim(),
      username: config.username.trim(),
      port: config.port > 0 ? config.port : 22,
      hostKeyFingerprint: config.hostKeyFingerprint.trim(),
      hasCredential:
        config.hasCredential || Boolean(password || privateKey),
    };
  });

  emit('save', {
    group: {
      id: form.id,
      name: form.name.trim(),
      strategy: 'priority',
      healthCheck: {
        intervalMs: form.intervalSec * 1000,
        timeoutMs: form.timeoutSec * 1000,
        probePath: form.probePath.trim() || '/',
        writeProbe: form.writeProbe,
      },
      failover: {
        maxAttempts: form.maxAttempts,
        cooldownMs: form.cooldownSec * 1000,
        failbackAfterMs: form.failbackSec * 1000,
        minDwellMs: form.minDwellSec * 1000,
      },
      endpoints,
    },
    credentials,
  });
}

function close() {
  if (props.saving) return;
  emit('close');
}
</script>

<template>
  <Teleport to="body">
    <div v-if="open" class="modal-backdrop" @mousedown.self="close">
      <section class="modal" role="dialog" aria-modal="true">
        <header class="modal-head">
          <div>
            <p class="eyebrow">{{ isEditing ? '编辑端点组' : '新建端点组' }}</p>
            <h2>{{ isEditing ? group?.name : '配置一组可自动切换的 SFTP 端点' }}</h2>
          </div>
          <button class="icon-button" type="button" @click="close">✕</button>
        </header>

        <div class="modal-body">
          <div class="form-section">
            <h3>基本信息</h3>
            <label class="field">
              <span>端点组名称</span>
              <input v-model="form.name" type="text" placeholder="例如：供应商 A" />
            </label>
          </div>

          <div class="form-section">
            <h3>健康检查</h3>
            <div class="form-grid">
              <label class="field">
                <span>检查间隔（秒）</span>
                <input v-model.number="form.intervalSec" type="number" min="5" />
              </label>
              <label class="field">
                <span>超时（秒）</span>
                <input v-model.number="form.timeoutSec" type="number" min="1" />
              </label>
              <label class="field">
                <span>探测路径</span>
                <input v-model="form.probePath" type="text" placeholder="/" />
              </label>
              <label class="checkbox-field">
                <input v-model="form.writeProbe" type="checkbox" />
                <span>允许写探测（上传并删除临时文件）</span>
              </label>
            </div>
          </div>

          <div class="form-section">
            <h3>故障转移</h3>
            <div class="form-grid">
              <label class="field">
                <span>最大尝试端点</span>
                <input v-model.number="form.maxAttempts" type="number" min="1" />
              </label>
              <label class="field">
                <span>失败冷却（秒）</span>
                <input v-model.number="form.cooldownSec" type="number" min="1" />
              </label>
              <label class="field">
                <span>自动切回等待（秒）</span>
                <input v-model.number="form.failbackSec" type="number" min="1" />
              </label>
              <label class="field">
                <span>最小停留（秒）</span>
                <input v-model.number="form.minDwellSec" type="number" min="1" />
              </label>
            </div>
          </div>

          <div class="form-section">
            <div class="section-head">
              <h3>端点</h3>
              <button class="button ghost small" type="button" @click="addEndpoint">
                添加端点
              </button>
            </div>

            <article
              v-for="(endpoint, index) in form.endpoints"
              :key="endpoint.id"
              class="endpoint-card"
            >
              <header class="endpoint-head">
                <strong>端点 {{ index + 1 }}</strong>
                <button
                  class="link-button danger"
                  type="button"
                  :disabled="form.endpoints.length <= 1"
                  @click="removeEndpoint(index)"
                >
                  删除
                </button>
              </header>

              <div class="form-grid">
                <label class="field">
                  <span>显示名称</span>
                  <input v-model="endpoint.label" type="text" placeholder="主节点" />
                </label>
                <label class="field">
                  <span>主机</span>
                  <input v-model="endpoint.host" type="text" placeholder="sftp.example.com" />
                </label>
                <label class="field">
                  <span>端口</span>
                  <input v-model.number="endpoint.port" type="number" min="1" max="65535" />
                </label>
                <label class="field">
                  <span>用户名</span>
                  <input v-model="endpoint.username" type="text" placeholder="demo" />
                </label>
                <label class="field">
                  <span>优先级（越小越优先）</span>
                  <input v-model.number="endpoint.priority" type="number" min="0" />
                </label>
                <label class="checkbox-field">
                  <input v-model="endpoint.enabled" type="checkbox" />
                  <span>启用该端点</span>
                </label>
              </div>

              <div class="form-grid">
                <label class="field">
                  <span>认证方式</span>
                  <select v-model="endpoint.authType">
                    <option value="password">密码</option>
                    <option value="privateKey">私钥</option>
                  </select>
                </label>

                <label
                  v-if="endpoint.authType === 'password'"
                  class="field span-two"
                >
                  <span>密码</span>
                  <input
                    v-model="endpoint.password"
                    type="password"
                    :placeholder="
                      endpoint.hasCredential
                        ? '已保存凭据，留空表示保持不变'
                        : '输入 SFTP 密码'
                    "
                  />
                </label>

                <template v-else>
                  <label class="field span-two">
                    <span>私钥内容</span>
                    <textarea
                      v-model="endpoint.privateKey"
                      rows="4"
                      :placeholder="
                        endpoint.hasCredential
                          ? '已保存私钥，留空表示保持不变'
                          : '-----BEGIN OPENSSH PRIVATE KEY-----'
                      "
                    />
                  </label>
                  <label class="field">
                    <span>私钥口令（可选）</span>
                    <input
                      v-model="endpoint.privateKeyPassphrase"
                      type="password"
                      placeholder="留空表示无口令"
                    />
                  </label>
                </template>
              </div>

              <div class="fingerprint-row">
                <label class="field grow">
                  <span>Host Key 指纹</span>
                  <input
                    v-model="endpoint.hostKeyFingerprint"
                    type="text"
                    placeholder="SHA256:...（留空则首次连接时信任并提示）"
                  />
                </label>
                <button
                  class="button ghost small"
                  type="button"
                  :disabled="probing === endpoint.id || !canProbeSaved"
                  :title="
                    canProbeSaved
                      ? '使用已保存的配置探测指纹'
                      : '请先保存端点组'
                  "
                  @click="probeFingerprint(endpoint)"
                >
                  {{ probing === endpoint.id ? '探测中…' : '探测指纹' }}
                </button>
              </div>
            </article>
          </div>

          <p v-if="error || saveError" class="form-error">
            {{ error || saveError }}
          </p>
        </div>

        <footer class="modal-foot">
          <button class="button ghost" type="button" @click="close">取消</button>
          <button
            class="button primary"
            type="button"
            :disabled="saving"
            @click="submit"
          >
            {{ saving ? '保存中…' : '保存配置' }}
          </button>
        </footer>
      </section>
    </div>
  </Teleport>
</template>

<style scoped>
.modal-backdrop {
  position: fixed;
  inset: 0;
  z-index: 100;
  display: grid;
  place-items: center;
  padding: 24px;
  background: rgb(5 8 14 / 72%);
  backdrop-filter: blur(8px);
}

.modal {
  display: flex;
  flex-direction: column;
  width: min(980px, 100%);
  max-height: calc(100vh - 48px);
  border: 1px solid var(--border);
  border-radius: 22px;
  background: var(--bg-soft);
  box-shadow: var(--shadow);
  overflow: hidden;
}

.modal-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  padding: 22px 26px 16px;
  border-bottom: 1px solid var(--border-soft);
}

.modal-head h2 {
  margin: 4px 0 0;
  font-size: 18px;
}

.icon-button {
  width: 32px;
  height: 32px;
  border: 1px solid var(--border);
  border-radius: 9px;
  background: var(--panel);
  color: var(--muted-strong);
  cursor: pointer;
}

.modal-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 20px 26px;
}

.form-section {
  padding: 16px 0;
  border-bottom: 1px solid var(--border-soft);
}

.form-section:last-of-type {
  border-bottom: 0;
}

.form-section h3 {
  margin: 0 0 12px;
  color: var(--accent);
  font-size: 12px;
  letter-spacing: 0.08em;
  text-transform: uppercase;
}

.section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 12px;
}

.section-head h3 {
  margin: 0;
}

.form-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px 16px;
}

.field {
  display: flex;
  flex-direction: column;
  gap: 6px;
  color: var(--muted);
  font-size: 11.5px;
}

.field.grow {
  flex: 1;
}

.field.span-two {
  grid-column: span 2;
}

.field input,
.field select,
.field textarea {
  width: 100%;
  padding: 9px 11px;
  border: 1px solid var(--border);
  border-radius: 9px;
  background: var(--panel);
  color: var(--text);
  font: inherit;
  font-size: 12.5px;
  outline: none;
  transition: border-color 140ms ease;
}

.field textarea {
  resize: vertical;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 11px;
  line-height: 1.6;
}

.field input:focus,
.field select:focus,
.field textarea:focus {
  border-color: rgb(94 234 212 / 60%);
}

.checkbox-field {
  display: flex;
  align-items: center;
  gap: 8px;
  align-self: end;
  padding: 9px 0;
  color: var(--muted-strong);
  font-size: 12px;
}

.checkbox-field input {
  accent-color: var(--accent-strong);
}

.endpoint-card {
  margin-top: 12px;
  padding: 16px;
  border: 1px solid var(--border-soft);
  border-radius: 14px;
  background: rgb(255 255 255 / 2%);
}

.endpoint-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 12px;
  font-size: 12px;
}

.link-button.danger {
  color: var(--danger);
}

.fingerprint-row {
  display: flex;
  align-items: flex-end;
  gap: 10px;
  margin-top: 12px;
}

.button.small {
  padding: 8px 12px;
  font-size: 11.5px;
}

.form-error {
  margin: 14px 0 0;
  padding: 10px 12px;
  border: 1px solid rgb(251 113 133 / 30%);
  border-radius: 9px;
  background: rgb(251 113 133 / 8%);
  color: #fecdd3;
  font-size: 12px;
}

.modal-foot {
  display: flex;
  justify-content: flex-end;
  gap: 10px;
  padding: 16px 26px 20px;
  border-top: 1px solid var(--border-soft);
  background: rgb(13 15 20 / 55%);
}
</style>
