# ServerManage (OpsKnowledge SFTP)

一款基于 **Java 21 + JavaFX 21** 构建的单进程 Windows 运维桌面应用，集 **Linux SSH/SFTP 文件管理**、**交互式 SSH 终端与实时状态/带宽监控**、**个人升级运维知识库（SQLite + 本地 RAG）**、**多模型 AI 知识助手** 以及 **双主题 + Wallpaper Engine 动态壁纸玻璃拟态外观** 于一体。

## 立即下载（Windows 免 Java 安装包）

无需预先安装 Java，下载后双击即可完成安装（支持自定义安装路径、创建桌面/开始菜单快捷方式、免管理员权限安装与卸载）：

- **Windows 10 / 11 (x64) 单文件安装包**：[**下载 ServerManage-1.4.0.exe (113.27 MB)**](https://github.com/liuguoyu001/ServerManage/releases/download/v1.4.0/ServerManage-1.4.0.exe)（已安装 `v1.0.0` / `v1.1.0` / `v1.2.0` / `v1.3.0` 可直接覆盖平滑升级，自动备份旧库为 `data.db.pre-v2.bak`）
- **全部历史版本与发布说明**：[GitHub Releases](https://github.com/liuguoyu001/ServerManage/releases/latest) ｜ [更新日志 (CHANGELOG.md)](./CHANGELOG.md)
- **SHA-256 校验值**：`0AE02914E57DDFB9C655531A39343D6C0BC9CABADE6BF29EBC84E971499B57E3`

> 首次下载运行若出现 Windows SmartScreen 提示（因开源项目未购买商业代码签名证书），点击 **更多信息 → 仍要运行** 即可。

## 核心特性

- **SSH / SFTP 文件管理**：
  - 支持密码与 RSA / ECDSA / Ed25519（含 OpenSSH 格式及私钥口令）认证，支持可选本地加密保存密码/口令，重启应用后一键直连。
  - 首次连接核验 SHA-256 主机指纹，指纹异常变更自动阻断。
  - **安全覆盖上传与下载（不破坏原文件）**：上传与下载均先写入同目录隐藏临时文件（`.part`）并完成大小校验后，再通过原子替换或自动保留旧文件备份（`.bak`，默认保留 7 天，失败自动回滚）发布；取消、断网、磁盘满或校验失败仅清理临时文件，原文件保持完整；支持遗留临时文件发现与二次确认清理。
  - **安全递归目录上传**：支持通过工具栏或直接拖拽本地文件夹上传；上传前强制展示扫描预览弹窗（目录/文件数、总大小、已排除项与跳过符号链接数，支持本次规则微调）；默认排除 `.git` / `node_modules` / `__pycache__` / `*.log`、强制跳过符号链接并阻断 `..`/绝对路径逃逸；单分支建目录失败仅中止受影响分支，整批取消仅清理本次新建空目录。
  - **可选三级 SHA-256 完整性校验**：默认低开销大小校验；开启 SHA-256 后优先调用 SFTP `check-file-name` 扩展，其次在用户显式允许时调用应用固定转义只读命令（`sha256sum` / `shasum` / `openssl`），均不支持时明确标注“仅完成大小校验”；哈希不一致立即拒绝发布并保留原远程文件。
  - **SQLite V2 上传历史与受控续传**：持久化保存最近 30 天上传历史（零明文凭据），支持一键再次上传（必走冲突检查）；异常退出重启后自动标记中断任务并提示人工确认清理或受控 `.part` 续传（校验服务器、路径、大小与修改时间，源文件变更自动从头上传）。
  - 异步目录浏览与缓存、8 阶段可视化上传队列（等待/检查冲突/等待确认/上传/校验/替换/完成/失败取消）、单文件安全删除（禁止直接删除目录）。
  - **连接状态驱动与断线自动感知**：统一区分未连接/连接中/已连接/连接不稳定/认证失败/主机指纹异常 6 类状态，未连接时禁用全部远端操作并提供一键跳转连接入口；后台轻量健康探针感知意外断线，支持可选受控自动重连（认证/指纹错误绝不循环重试）。
- **交互式 SSH 终端 & 实时系统监控**：
  - 独立 PTY 交互式命令行（支持 ANSI 清洗、`Ctrl+C` 中断与上下键历史命令）。
  - 终端顶部四宫格实时看板：**CPU 占用（含核心数与 1/5/15 分钟平均负载）**、**网络带宽（主网卡识别、Mbps/Kbps 与 KB/s 双单位、双色实时波形图、峰值与累计流量）**、**内存与 Swap 占用**、**根目录磁盘空间**，通过独立只读 SSH `ChannelExec` 通道采样，不阻塞文件传输与终端输入。
- **个人升级知识库 & 本地 RAG AI 助手**：
  - 支持 Markdown 编写与 `.md` / `.doc` / `.docx` / `.txt` / `.pdf` 文档批量导入；响应式两行卡片列表支持未选中全宽、分栏比例记忆与全键盘操作（`↑/↓` / `Enter` / `Ctrl+S` / `Esc`）。
  - 支持只读扫描当前连接服务器的目录结构并自动生成带服务器标签的草稿知识库条目。
  - **严格知识可信度与确定性引用校验**：默认仅检索**已验证**手册，提供显式“包含草稿 / 包含已过时”开关；回答生成后由程序剥离代码块确定性校验所有 `[REF-n]` 编号，非法或缺失引用自动告警且禁止标为已验证、仅允许保存为草稿。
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
产物位于 `target\installer\ServerManage-1.4.0.exe`（版本号自动读取自 `pom.xml`）。

### 独立验收验证
```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\verify-release.ps1 -JdkHome "C:\path\to\jdk-21"
```
