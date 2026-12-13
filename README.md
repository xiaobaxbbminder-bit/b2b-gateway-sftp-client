# B2B Gateway SFTP Client

一个支持**多端点自动故障转移**的 SFTP 桌面客户端。

服务商通常会提供多个 SFTP 服务器。本客户端把同一服务商的多个服务器配置成一个“端点组”，当活动端点不可用时，会按优先级自动切换到下一个健康端点，而不是要求用户手动修改服务器地址。

## 已实现功能

- Electron + Vue 3 + TypeScript 桌面界面
- Java 21 sidecar，使用 Apache MINA SSHD 处理 SFTP
- 端点组、优先级、启用/禁用
- TCP / SSH 认证 / SFTP `stat` 分层健康检查
- 周期健康检查 + 熔断冷却
- 活动连接故障后自动切换
- 主节点恢复后自动切回（可配置等待时间）
- 手动切换到指定端点并固定，可一键恢复自动切换
- Host Key 指纹固定；未配置时采用 TOFU 并提示
- 认证失败、Host Key 不匹配不会触发切换
- 本地 / 远程双栏文件管理器（Element Plus 表格、按钮、面包屑和分隔条）
- 本地文件拖到远程面板上传，远程文件拖到本地面板下载
- 支持多选、拖到文件夹行、双击传输
- 目标文件已存在时提示覆盖 / 跳过 / 取消
- 上传临时文件 + rename，下载 `.part` 断点续传
- 凭据通过 Electron `safeStorage` 保存，不暴露给渲染进程
- 三端构建配置：Windows / macOS / Linux

## 架构

```text
┌──────────────────────────────────────────────┐
│ Electron                                     │
│                                              │
│  Renderer (Vue 3 + Pinia + TypeScript)       │
│        │ contextBridge / IPC                 │
│  Main process (TypeScript)                   │
│    - 配置与凭据管理                          │
│    - sidecar 进程生命周期                    │
│    - IPC 路由                                │
│        │ stdin/stdout NDJSON JSON-RPC        │
│  Java 21 sidecar                             │
│    - Apache MINA SSHD                        │
│    - 健康检查 / 熔断 / 故障转移              │
│    - 上传下载 / 断点续传                     │
└──────────────────────────────────────────────┘
```

文件内容不通过 JSON-RPC 传输，IPC 只传递本地路径、远端路径、进度和事件。

## 环境要求

- Node.js 22.12+（Electron 45 的要求，当前开发环境为 Node 24）
- JDK 21（编译 target 与 `jlink` 运行时）
- Maven 3.9+
- Windows / macOS / Linux

Maven 使用 `maven.compiler.release=21`；`scripts/build-jre.mjs` 会寻找 JDK 21，也可以通过 `JAVA21_HOME` 指定。

## 快速开始

```bash
npm install
npm run build:sidecar
npm run dev
```

或者一步完成构建 sidecar 并启动开发模式：

```bash
npm run dev:full
```

生产构建预览：

```bash
npm run build:sidecar
npm run build
npm start
```

## 使用方式

1. 点击左侧「+」新建端点组。
2. 添加同一服务商提供的多个 SFTP 端点，设置优先级（数字越小越优先）。
3. 填写主机、端口、用户名和密码/私钥。
4. 推荐点击「探测指纹」获取 Host Key 并保存；留空则首次连接时信任并给出提示。
5. 保存后点击「连接」。
6. 主节点不可用时，客户端会按配置自动切换，并在「运行事件」中显示原因。
7. 端点卡片上的「切换」可以手动指定当前端点；切换后会显示「已固定」，此时自动切回暂停，点击「恢复自动切换」即可解除。
8. 连接后左侧显示本地目录，右侧显示远端目录。把文件从左侧拖到右侧即可上传，从右侧拖到左侧即可下载。
9. 支持 Ctrl/Cmd 多选后一次拖拽多个文件；拖到文件夹行会以该文件夹为目标目录。
10. 双击本地文件可上传，双击远程文件可下载。目标已存在时会弹出覆盖 / 跳过 / 取消选择。

左右两栏中间使用 Element Plus Splitter，可以拖动调整宽度，比例会自动记住。

### 健康检查与故障转移默认值

| 配置项 | 默认值 |
|---|---|
| 健康检查间隔 | 30 秒 |
| 连接/探测超时 | 10 秒 |
| 最大尝试端点数 | 3 |
| 失败冷却 | 30 秒 |
| 自动切回等待 | 5 分钟 |
| 最小停留时间 | 5 分钟 |

这些都可以在端点组编辑器中修改。

### 哪些错误会触发切换

| 错误 | 是否切换 |
|---|---|
| DNS 失败、连接超时、连接被拒 | 是 |
| SSH 握手失败、连接重置 | 是 |
| 传输中断、远端 IO 错误 | 是（安全重试） |
| 用户名/密码/私钥错误 | 否 |
| Host Key 指纹不匹配 | 否，安全告警 |
| 目录不存在、权限不足 | 否 |

## 配置与凭据

- 配置保存在 Electron `userData` 目录下的 `config.json`
- 凭据使用 `safeStorage` 加密后写入 `secrets.json`
- Linux 下如果系统没有可用钥匙串（例如 `basic_text`），凭据只保存在当前进程内存中，重启后需要重新输入，界面会提示
- 渲染进程永远拿不到密码或私钥内容

## 打包

```bash
npm run build:jre
npm run package   # 生成 dist/linux-unpacked 等未压缩目录
npm run dist      # 生成安装包
```

`build:jre` 使用 `jlink` 生成裁剪后的 Java 21 运行时，electron-builder 会把以下内容放到 `resources`：

```text
resources/
├── jre/
└── sidecar/
    ├── sftp-sidecar.jar
    └── lib/
```

sidecar 使用瘦 jar + 独立依赖目录，避免 BouncyCastle 的签名 JAR 被 shade 破坏。

注意：`jlink` 不能跨平台生成运行时，三端发布应在对应平台或 CI runner 上分别构建。macOS 还需要处理嵌套 JRE 的签名和公证。

## 项目结构

```text
├── src/
│   ├── main/                 # Electron 主进程
│   │   ├── config/store.ts   # 配置 + safeStorage 凭据
│   │   └── sidecar/          # Java sidecar 进程与 JSON-RPC
│   ├── preload/              # contextBridge API
│   ├── renderer/             # Vue 3 + Pinia
│   └── shared/               # 共享类型
├── sidecar/                  # Java 21 + Apache MINA SSHD
│   └── src/main/java/com/b2bgateway/sftp/
│       ├── model/            # 端点组配置
│       ├── rpc/              # NDJSON JSON-RPC
│       ├── sftp/             # MINA SSHD 封装、错误分类
│       └── service/          # 健康检查、故障转移、传输
├── scripts/build-jre.mjs     # jlink 运行时
└── electron-builder.yml
```

## 常用命令

| 命令 | 说明 |
|---|---|
| `npm run dev` | 开发模式 |
| `npm run build:sidecar` | 构建 Java sidecar |
| `npm run typecheck` | TypeScript / Vue 类型检查 |
| `npm run build` | 类型检查 + 构建 Electron |
| `npm run build:jre` | 生成 Java 21 运行时 |
| `npm run package` | 打包未压缩应用目录 |
| `npm run dist` | 打包安装包 |
| `mvn -f sidecar/pom.xml test` | Java 单元测试 |

## 本地测试 SFTP 服务器

项目自带一个基于 Apache MINA SSHD 的测试服务器（用户名 `demo`，密码 `secret`）：

```bash
npm run build:sidecar
mvn -f sidecar/pom.xml test-compile
java -cp "sidecar/target/test-classes:sidecar/target/sftp-sidecar.jar:sidecar/target/lib/*" \
  com.b2bgateway.sftp.TestSftpServer 2222 /tmp/sftp-root
```

再在另一个端口启动第二个实例，就可以在客户端里模拟主备切换：

```bash
java -cp "sidecar/target/test-classes:sidecar/target/sftp-sidecar.jar:sidecar/target/lib/*" \
  com.b2bgateway.sftp.TestSftpServer 2224 /tmp/sftp-root
```

如果传入第三个参数（`authorized_keys` 路径），测试服务器也会接受公钥认证。

## Linux 沙箱说明

当前开发环境是 Ubuntu 23.10+ 一类默认通过 AppArmor 限制非特权 user namespace 的发行版，且 Electron 的 `chrome-sandbox` 不是 root setuid 程序，因此开发和预览脚本带了 `--no-sandbox`。

正式环境建议恢复沙箱：

```bash
sudo chown root:root node_modules/electron/dist/chrome-sandbox
sudo chmod 4755 node_modules/electron/dist/chrome-sandbox
```

打包后的 Linux 应用如果遇到 `No usable sandbox!`，可以修复 `chrome-sandbox` 权限，或临时用 `--no-sandbox` 启动。Windows / macOS 不受此问题影响。

## 当前限制

- 自动故障转移目前以“端点组”为单位，同一组内同一时间只有一个活动连接
- 上传失败后默认从头重试；下载支持 `.part` 断点续传
- 删除/移动等破坏性操作不会自动重试
- 暂不支持文件夹递归上传/下载，拖拽只处理文件
- 暂不支持从系统文件管理器直接拖入远程面板
- Host Key 留空时采用首次使用信任，生产环境建议固定指纹
- 安装包签名、公证和 CI 三端构建尚未配置
