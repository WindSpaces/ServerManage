# ServerManage (OpsKnowledge SFTP)

一款基于 **Java 21 + JavaFX 21** 构建的单进程 Windows 运维桌面应用，集 **Linux SSH/SFTP 文件管理**、**交互式 SSH 终端与实时状态/带宽监控**、**个人升级运维知识库（SQLite + 本地 RAG）**、**多模型 AI 知识助手** 以及 **双主题 + Wallpaper Engine 动态壁纸玻璃拟态外观** 于一体。

## 立即下载（Windows 免 Java 安装包）

无需预先安装 Java，下载后双击即可完成安装（支持自定义安装路径、创建桌面/开始菜单快捷方式、免管理员权限安装与卸载）：

- **最新正式版直链下载（v2.0.0）**：[ServerManage-2.0.0.exe](https://github.com/liuguoyu001/ServerManage/releases/download/v2.0.0/ServerManage-2.0.0.exe)（`113.44 MB`，支持从旧版平滑升级，迁移前自动执行 SQLite 一致性快照并校验 `data.db.pre-v4.bak` / `data.db.pre-v3.bak` / `data.db.pre-v2.bak`）
- **安装包 SHA-256 校验值**：`F54A0263994BABD8FF774E0810B3F5A8D0766D8E370801806CB7C3004735F572`
- **发布页面与历史版本**：[GitHub Releases](https://github.com/liuguoyu001/ServerManage/releases) · [v2.0.0 发布详情](https://github.com/liuguoyu001/ServerManage/releases/tag/v2.0.0)
- **完整更新记录**：[更新日志 (CHANGELOG.md)](./CHANGELOG.md)

> 首次下载运行若出现 Windows SmartScreen 提示（因开源项目未购买商业代码签名证书），点击 **更多信息 → 仍要运行** 即可。

## 核心特性

- **SSH / SFTP 文件管理**：
  - 支持密码与 RSA / ECDSA / Ed25519（含 OpenSSH 格式及私钥口令）认证，支持可选本地加密保存密码/口令，重启应用后一键直连。
  - 首次连接核验 SHA-256 主机指纹，指纹异常变更自动阻断。
  - **安全覆盖上传与可恢复发布（不破坏原文件）**：上传与下载均先写入同目录隐藏临时文件（`.part`）并校验后发布；不保留备份的覆盖仅在服务端支持真正原子覆盖时放行，保留备份时先在 SQLite V3 落盘可恢复发布计划再移动原文件，两次重命名间断网或崩溃可在重启/重连后通过 4 态恢复向导还原旧文件或人工确认续发；未决恢复记录与受保护备份永不被过期清理删除。
  - **安全递归目录上传**：支持通过工具栏或直接拖拽本地文件夹上传；上传前强制展示扫描预览弹窗（目录/文件数、总大小、已排除项与跳过符号链接数，支持本次规则微调）；默认排除 `.git` / `node_modules` / `__pycache__` / `*.log`、强制跳过符号链接并阻断 `..`/绝对路径逃逸；单分支建目录失败仅中止受影响分支，整批取消仅清理本次新建空目录。
  - **可选三级 SHA-256 完整性校验**：默认低开销大小校验；开启 SHA-256 后优先调用 SFTP `check-file-name` 扩展，其次在用户显式允许时调用应用固定转义只读命令（`sha256sum` / `shasum` / `openssl`），均不支持时明确标注“仅完成大小校验”；哈希不一致立即拒绝发布并保留原远程文件。
  - **SQLite V3 上传历史、同服绑定与分级续传**：持久化保存最近 30 天上传历史（零明文凭据），默认“再次上传”严格绑定原服务器，跨服务器操作须经独立“上传到当前服务器”双重目标确认；仅当开启且服务端支持 SHA-256 时启用“安全续传”（严防损坏片段发布），未启用时默认禁用，仅可经高风险确认显式选择“仅按大小续传”。
  - 异步目录浏览与缓存、8 阶段可视化上传队列（等待/检查冲突/等待确认/上传/校验/替换/完成/失败取消）、单文件安全删除（禁止直接删除目录）。
  - **连接状态驱动与断线自动感知**：统一区分未连接/连接中/已连接/连接不稳定/认证失败/主机指纹异常 6 类状态，未连接时禁用全部远端操作并提供一键跳转连接入口；后台轻量健康探针感知意外断线，支持可选受控自动重连（认证/指纹错误绝不循环重试）。
- **交互式 SSH 终端 & 实时系统监控**：
  - 独立 PTY 交互式命令行（支持 ANSI 清洗、`Ctrl+C` 中断与上下键历史命令）。
  - 终端顶部四宫格实时看板：**CPU 占用（含核心数与 1/5/15 分钟平均负载）**、**网络带宽（主网卡识别、Mbps/Kbps 与 KB/s 双单位、双色实时波形图、峰值与累计流量）**、**内存与 Swap 占用**、**根目录磁盘空间**，通过独立只读 SSH `ChannelExec` 通道采样，不阻塞文件传输与终端输入。
- **升级任务闭环工作台（P3-1）**：
  - 支持从知识库手册一键创建升级任务（或先建任务再按需绑定手册），锁定创建时的不可变手册原文快照与版本号，后续修改手册不污染既有任务并支持一键行级差异对比；基于草稿手册创建的任务持续展示警示徽章。
  - 支持关联当前服务器上传与校验记录、以确定性解析器（零 AI 调用）自动抽取“升级前检查 / 人工执行步骤 / 升级后验证 / 回滚方案”清单，每条命令明文展示并支持 **`复制命令`**（绝不自动执行服务器命令）。
  - 严格人工验证门禁：失败或已回滚必须填写原因且绝不更新/晋升手册；成功任务仅在用户显式确认已完成真实服务器人工验证时，才刷新已验证手册的最近验证时间与服务器标签。
- **个人升级知识库治理 & 多轮本地 RAG AI 助手（P3-2 / P3-3）**：
  - 支持 Markdown 编写与 `.md` / `.doc` / `.docx` / `.txt` / `.pdf` 文档批量导入；导入前自动四维查重（内容 SHA-256 / 标题 / 应用+版本 / 文本相似度），支持差异对比后选择「替换现有草稿 / 创建为新版本 / 跳过」。
  - **不可变版本历史、复核提醒与完整 ZIP 备份恢复**：每次保存自动归档修订版本并支持任意两版本行级 Diff；支持为手册设置复核周期/复核日期（到期柔和提醒“待复核”，绝不破坏性篡改状态）；支持导出含 SHA-256 校验的无凭据知识库 ZIP 备份，并在恢复前强制验签预览、单事务原子恢复。
  - 响应式两行卡片列表支持未选中全宽、分栏比例记忆与全键盘操作（`↑/↓` / `Enter` / `Ctrl+S` / `Esc`）；支持只读扫描当前连接服务器的目录结构并自动生成带服务器标签的草稿知识库条目。
  - **严格知识可信度与确定性引用校验**：默认仅检索**已验证**手册，提供显式“包含草稿 / 包含已过时”开关；回答生成后由程序剥离代码块确定性校验所有 `[REF-n]` 编号与关键操作章节引用完整性，存在非法编号、正文无引用或关键操作章节缺失引用（`INCOMPLETE_CITATIONS`）均禁止标为已验证、仅允许保存为草稿，且编辑页保存时自动重跑校验防止改状态下拉框绕过。
  - **多轮追问、本地反馈与未命中问题管理**：支持携带结构化上下文继续追问（持续展示“正在继续当前问答上下文”横幅与“新话题”重置，优先保留原始问题、最新摘要与完整不截断命令块，且绝不绕过草稿/已过时状态规则）；支持纯本机问答反馈标注与 Markdown 导出，以及未命中问题自动归集与一键转新建手册草稿。
  - 内置 30 家 OpenAI 兼容 / 原生 AI 模型预设与动态模型拉取，结合本地向量 + 中文关键词混合检索；同时支持通过本机 Chrome / Edge `--app` 独立应用窗口直接访问网页版 Gemini。
  - **严格安全边界**：AI 知识助手仅提供分析与可复制命令代码块，绝不自动在服务器执行任何命令。
- **专注模式 / 双主题 & Wallpaper Engine 动态壁纸工坊**：
  - 内置 **专注模式（高对比运维界面，暂停并释放动态壁纸资源）** 与 **个性化模式（玻璃拟态动态壁纸）** 一键切换，搭配 **深色现代渐变** 与 **浅色天蓝办公** 两套主题，新装默认专注模式，老用户升级保留原有壁纸偏好；全应用下拉菜单采用实时局部背景高斯模糊毛玻璃与高对比悬停高亮。
  - 点击右下角 **`✦ 壁纸工坊`** 或按 **`Alt + Shift + T`** 打开工坊：自动发现本地 Steam Wallpaper Engine Workshop (`431960`) 壁纸（支持 `.mp4` 与 `scene.pkg` 内嵌视频/静图解包缓存）、支持导入本地视频/图片、自由调节遮罩暗度/面板玻璃浓度/背景模糊、静音与失焦省电暂停。

## 安全与本地隐私

- **双层本地加密保险库（Windows DPAPI + AES-256-GCM）**：
  - 支持可选加密保存服务器 SSH 密码、私钥口令以及 AI API Key。
  - 随机 256-bit 主密钥由 **Windows DPAPI (`CurrentUser`)** 封装存放在 `%LOCALAPPDATA%\OpsKnowledgeSftp\vault.key`（其他电脑或其他 Windows 用户无法解密）；密文数据通过 **AES-256-GCM + 随机盐/IV + PBKDF2-HMAC-SHA256 + AAD 校验** 原子写入 `secrets.vault`。
  - 保险库与密钥文件强制收紧为**仅当前用户可读写（NTFS ACL）**；已保存密码绝不回填明文输入框、绝不写入 SQLite 或日志，退出应用时清零内存凭据，取消勾选/清除/删库同步彻底销毁。
- 业务数据存储于 `%LOCALAPPDATA%\OpsKnowledgeSftp\data.db`（SQLite WAL 模式）。

## 技术栈

| 层级 | 技术选型 |
| --- | --- |
| 运行时 & GUI | Java 21, JavaFX 21.0.5 (`controls` / `graphics` / `media`) |
| SSH / SFTP | Apache MINA SSHD 2.14.0, Bouncy Castle 1.79, EdDSA 0.3.0 |
| 本地存储 & JSON | SQLite JDBC 3.47.1.0, Jackson 2.18.2 |
| 文档解析 | Apache POI 5.3.0, Apache PDFBox 3.0.3 |
| 日志 & 测试 | SLF4J 2.0.16, Logback 1.5.12, JUnit 5.11.4 |
| 打包发布 | Maven + JDK 21 `jpackage`（免 Java 自包含 Windows 镜像） |

## 本地构建与打包

### 前置条件
- **JDK 21**（需包含 `jpackage`，如 Eclipse Temurin JDK 21；`pom.xml` 已内置 Maven Enforcer 在编译前自动拦截低于 Java 21 的环境）
- **Maven 3.8+**

### 运行测试
```powershell
mvn test
```

### 开发模式运行
```powershell
mvn javafx:run
```

### 打包 Windows 免 Java 自包含应用 / 单文件安装包

1. **打包免安装版应用镜像**：
```powershell
powershell -ExecutionPolicy Bypass -File .\packaging\package-windows.ps1 -JdkHome "C:\path\to\jdk-21"
```
产物位于 `target\dist\OpsKnowledgeSftp\OpsKnowledgeSftp.exe`。

2. **打包单文件 Windows 安装包（需 WiX Toolset 3.14）**：
```powershell
powershell -ExecutionPolicy Bypass -File .\packaging\package-windows.ps1 -JdkHome "C:\path\to\jdk-21" -WixHome "C:\path\to\wix314" -Installer
```
产物位于 `target\installer\ServerManage-2.0.0.exe`（版本号自动读取自 `pom.xml`）。

### 独立验收验证
```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\verify-release.ps1 -JdkHome "C:\path\to\jdk-21"
```
