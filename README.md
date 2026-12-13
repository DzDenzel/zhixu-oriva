<div align="center">

# 知序 ORIVA

**知你所想，序你所行。**

开源的个人助理：日程与计划在手机上本地优先地运行，数据同步到你自己部署的后端。

[![Release](https://img.shields.io/github/v/release/DzDenzel/zhixu-oriva?label=release)](https://github.com/DzDenzel/zhixu-oriva/releases)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
![Android 7.0+](https://img.shields.io/badge/Android-7.0%2B-3DDC84)
![Backend](https://img.shields.io/badge/backend-Spring%20Boot%20%7C%20Docker-6DB33F)

[下载 App](https://github.com/DzDenzel/zhixu-oriva/releases/latest) · [部署后端](deploy/README.md) · [插件开发](android/tools/plugin-sdk/README.md) · [更新记录](https://github.com/DzDenzel/zhixu-oriva/releases)

</div>

<p align="center">
  <img src="docs/screenshots/today-ink.png" width="240" alt="今日页 · 墨序主题">
  <img src="docs/screenshots/today-atlas.png" width="240" alt="今日页 · 星图主题">
  <img src="docs/screenshots/today-phosphor.png" width="240" alt="今日页 · 荧屏主题">
</p>

---

## 简介

知序 ORIVA 由三部分组成：

- **Android App**：管理日程、计划与执行记录。所有操作先写入本机，离线可用，联网后自动补传。
- **自建后端（含内置 Web 门户）**：开源的 Spring Boot 服务，用 Docker 一条命令部署在自己的服务器、家用电脑或 NAS 上，供多台设备同步。Web 门户直接随后端在同一端口提供，打开电脑浏览器即可使用，无需单独安装电脑客户端。本项目不运营托管服务，数据只存在你的设备和你的服务器上。
- **插件**：可为 App 增加能力和界面，JS/TS 插件通过 `.pljs` 包分发。

> *English:* ORIVA is an open-source, local-first personal assistant for Android. Your schedules and plans live on your phone and sync to a backend you host yourself (Docker, one command). No hosted service, no third-party data storage. MIT licensed.

## 功能

**日程与计划**
- 日程、计划、提醒；全天日程与定时安排分开展示
- 日晷式今日视图：一眼看清一天里什么时候做什么
- 闹钟式提醒：开始前弹出提醒浮窗与倒计时，计划开始时锁屏亮屏提醒，进行中收进状态栏胶囊显示剩余时间
- 提醒检查：一页列出让提醒准时需要的系统设置，可选用系统日历再提醒一次；系统推迟提醒时如实告知推迟了多久
- 八种计划类型，也可以自定义类型
- 重复计划提前结束时，可以选择「只结束今天」或「结束整个计划」
- 日程地点：系统定位与地图选点，可搜索附近地点
- 执行记录与报告，支持导出 JSON、CSV、ICS

**统计**
- 「我的节奏」：按周、按月查看完成情况，可往前翻看
- 包含本机尚未上传到后端的执行记录

**多设备同步**（v2.1 新增）
- 连接你自己部署的后端，多台设备同步日程与计划
- 两台设备改了同一条内容时，由你选择保留哪个版本，不会悄悄覆盖
- 远端一次删除大量数据时先暂停并请你确认，防止误清空
- 离线修改联网后自动补传，重复提交不会产生重复数据

**界面**
- 六套主题：墨序（随系统明暗）、青瓷、暮霞、构成、星图、荧屏
- 所选主题从冷启动第一屏起保持一致（Android 13 及以上）

**助理与插件**
- 本地助理：理解常见的时间管理指令，任何写入都先给出草稿、确认后才保存
- 插件工坊：支持官方与第三方来源，下载前校验摘要、签名、来源与申请的权限
- 内置插件承载系统能力；JS/TS 插件运行在 QuickJS 沙箱中，可以向界面贡献内容

## 快速开始

知序由 **Android App**、**自建后端（含内置 Web 门户）**与**插件**组成。只用一台手机时可以从本地模式开始。需要用电脑浏览器管理日程与计划，或在多台设备间同步时，再部署后端。

### 1. 安装 App

在 [Releases](https://github.com/DzDenzel/zhixu-oriva/releases/latest) 下载 `zhixu-oriva-<版本>.apk` 并安装。安装前建议按[校验发布文件](#校验发布文件)核对哈希与签名。

已安装 v2.0 ~ v2.2 的用户直接覆盖安装即可，数据、登录状态和主题都会保留，**请勿先卸载**。

首次打开时选择「仅本地使用」即可离线使用。之后随时可以在设置里连接自己的后端。

### 2. 在电脑 / 服务器一键启动后端与 Web 门户

安装并启动 Docker，确认 Docker Compose 为 2.24.4 或更新版本。从仓库下载源码 ZIP 并解压，在解压后的 `deploy/` 目录打开终端，执行对应系统的命令。

```sh
# Linux / macOS / NAS
sh install.sh
```

```powershell
# Windows PowerShell
powershell -ExecutionPolicy Bypass -File .\install.ps1
```

脚本会拉取公开镜像 `ghcr.io/dzdenzel/zhixu-oriva-backend`，自动生成数据库、Redis 和 JWT 密钥，再启动 MySQL、Redis 与后端。数据库和 Redis 不对外开放端口；重复运行不会覆盖已有数据。

启动后，同一个 `http://<电脑局域网IP>:8080/` 地址就是电脑 Web 门户。将 `<电脑局域网IP>` 换成安装脚本显示的主机局域网 IP。Web 门户直接使用后端的端口，无需单独安装电脑客户端。

### 3. 首次连接与双端同步

1. 在电脑浏览器打开初始化页。家用局域网通常使用 `http://<电脑局域网IP>:8080/`，公网服务器须通过 HTTPS 域名访问（也可先通过 SSH 端口转发打开初始化页）。输入一次性初始化口令，设置所有者账号和密码，再确认手机可访问的地址以生成连接二维码。
2. 使用局域网地址时，让手机与部署后端的电脑处于同一局域网。在手机 App 首次打开时选「连接我的后端」，或进入「设置 → 后端连接」。扫描或导入二维码只配置后端地址，也可以直接粘贴服务器地址。保存后用刚设置的账号和密码登录；若出现待审批页面，请按提示确认新设备。
3. 电脑浏览器继续使用同一个后端地址打开 Web 门户，登录同一账号。连接后，手机与电脑通过 SSE 实时自动同步日程与计划的更新。

公网 HTTPS、升级、备份恢复和网络排障见 [部署说明](deploy/README.md)。升级后端时数据库会自动迁移，升级前建议先备份。

## 架构

```mermaid
flowchart LR
  subgraph Phone["Android App"]
    UI["Compose 界面"] --> Room[("Room 本地库")]
    Room --> Sync["同步与补传"]
    Plugins["插件宿主<br/>DEX · QuickJS"] --> UI
  end
  Sync -- "HTTPS / 局域网" --> API
  subgraph Server["你的服务器（Docker）"]
    API["Spring Boot 后端"] --> DB[("MySQL 8")]
    API --> Cache[("Redis")]
  end
```

App 的所有写入先落到本机 Room 数据库，界面只读本机数据；同步层在后台与后端交换完整快照，冲突与批量删除交给用户确认。后端数据库结构由 Flyway 管理，升级镜像时自动迁移。

## 项目结构

| 目录 | 内容 |
|---|---|
| `android/app` | 应用入口、导航、主题与启动 |
| `android/core-*` | 接口、本地库、同步、执行引擎、免打扰、安全、设计组件、插件宿主 |
| `android/feature-*` | 今日 / 计划、统计、设置、引导等界面 |
| `android/tools/plugin-sdk` | JS/TS 插件 SDK、模板、打包与校验工具 |
| `backend/oriva-*` | Java 21 / Spring Boot / MyBatis：账户、计划、日程、策略、记录、同步 |
| `backend/plugins` | 插件目录与已签名示例包 |
| `deploy` | Docker 镜像、Compose 编排、安装 / 备份 / 恢复脚本、可选 HTTPS（Caddy） |

## 从源码构建

<details>
<summary><b>Android</b></summary>

需要 JDK 21、Android SDK 36（Build Tools 36.0.0）、NDK 27.0.12077973、CMake 3.22.1。Gradle 版本由仓库自带的 wrapper 固定。

```sh
cd android
./gradlew testDebugUnitTest lintDebug assembleDebug
```

- debug 构建默认使用本地模拟数据接口；连接真实后端时加 `-PORIVA_USE_MOCK=false`（兼容 `-PPLANLOCK_USE_MOCK=false`）。
- 地图与地点搜索使用[天地图](https://www.tianditu.gov.cn/)，需要在 `android/local.properties` 中配置自己申请的 Key：`TIANDITU_KEY=你的Key`（该文件不入库）。未配置时地图回退为 OpenStreetMap 瓦片，地点搜索使用系统 Geocoder。
- release 构建始终使用真实接口，输出未签名 APK：`./gradlew :app:assembleRelease -PORIVA_USE_MOCK=false`，再用 `zipalign` 和 `apksigner` 以你自己的密钥签名。自行签名的 APK 证书与官方版本不同，不能覆盖安装官方版本。
- 最低支持 Android 7.0（API 24）。

</details>

<details>
<summary><b>后端（不使用 Docker）</b></summary>

需要 JDK 21、Maven 3.9+、MySQL 8 与 Redis。先创建 UTF-8 数据库 `oriva`（或 `ORIVA_DB_NAME`，默认兼容 `planlock`），并通过环境变量提供凭据：

| 环境变量 | 说明 |
|---|---|
| `ORIVA_DB_USER` / `ORIVA_DB_PASSWORD` | MySQL 用户与口令（口令必填；兼容旧 `PLANLOCK_*` 前缀） |
| `ORIVA_REDIS_HOST` / `ORIVA_REDIS_PORT` / `ORIVA_REDIS_PASSWORD` | Redis 连接，默认 `localhost:6379` |
| `ORIVA_JWT_SECRET` | 至少 32 字节的随机密钥（必填） |
| `ORIVA_PLUGIN_DIRECTORY` | 插件目录，默认为启动目录下的 `plugins` |
| `SPRING_DATASOURCE_URL` | 需要时覆盖默认连接串 `localhost:3306/${ORIVA_DB_NAME:planlock}` |

```sh
cd backend
mvn clean verify
java -jar oriva-app/target/oriva-app-2.8.0.jar
```

默认监听 8080 端口。Flyway 会在空库上自动建表；已有数据库接入前请先备份并核对迁移历史，不要对存量库直接导入建表脚本。

</details>

<details>
<summary><b>插件 SDK</b></summary>

需要 Node.js 22+：

```sh
cd android/tools/plugin-sdk
npm ci
npm run verify
```

包格式、签名与发布见 [SDK 说明](android/tools/plugin-sdk/README.md)，服务端插件目录见 [插件目录说明](backend/plugins/README.md)。官方与第三方来源的签名私钥不随源码提供；自建来源须配置自己的签名与信任关系。

</details>

## 安全与隐私

- **数据归属**：本项目不运营托管服务；你的日程、计划与执行记录只存储在你的设备和你部署的后端上。
- **App 访问的外部服务**：除你配置的后端与插件目录外：
  - **地图与地点（官方版本）**：使用[天地图](https://www.tianditu.gov.cn/)（`tianditu.gov.cn`）。加载底图与注记时发送当前视野的缩放级别和瓦片编号；搜索地点时发送你输入的关键词和搜索中心坐标；地图选点时发送所选坐标以反查地名。请求附带应用的天地图 Key，服务方也可见网络地址。自行编译且未配置 Key 时，底图改用 [OpenStreetMap](https://www.openstreetmap.org/copyright) 瓦片服务（`tile.openstreetmap.org`），地点搜索与反查使用 Android 系统 Geocoder（服务提供方由设备决定）。
  - **天气**：向 [Open-Meteo](https://open-meteo.com/) 发送你搜索的城市名（`geocoding-api.open-meteo.com`）或所选城市的经纬度与时区（`api.open-meteo.com`）。
  - 以上请求都不携带知序账号凭据、日程标题或日程备注。系统定位需要定位授权；手动设置的天气地点保持有效，直到你选择使用当前位置。
- **系统日历（可选）**：打开「用系统日历再提醒一次」后，知序在手机上新建一个本地日历（不属于任何在线账号，不会同步到云端），写入计划名称与时间用于提醒；关闭后删除该日历。
- **地图组件与署名**：地图组件为 [osmdroid 6.1.20](https://github.com/osmdroid/osmdroid)（Apache-2.0），坐标使用 WGS84，地图上保留图源署名。使用 OpenStreetMap 图源时遵守其[瓦片使用政策](https://operations.osmfoundation.org/policies/tiles/)：独立应用 User-Agent、至少七天缓存，不提供区域预取或离线下载。
- **传输**：公网地址强制 HTTPS。局域网 HTTP 仅对连接配置中显式允许、且解析结果全部为私网地址的端点生效，不放宽系统全局的明文传输策略。
- **部署默认值**：密钥在安装时随机生成且仅当前用户可读；数据库与 Redis 不暴露端口；部署模式关闭公开注册与验证码登录。
- **连接配置**：二维码与连接 JSON 只包含公开字段（实例名称、地址等），不含密码或令牌。
- **插件**：安装前校验摘要、签名与来源；插件申请的能力须用户授权。

发现安全问题请通过 GitHub 私密漏洞报告（Security → Report a vulnerability）联系，不要直接公开 Issue。

## 校验发布文件

每个 Release 附带 `SHA256SUMS` 和公开签名证书 `oriva-release.cer`。

```sh
sha256sum -c SHA256SUMS
apksigner verify --print-certs zhixu-oriva-2.7.0.apk
```

Windows 可用 `Get-FileHash .\zhixu-oriva-2.7.0.apk -Algorithm SHA256`。将 `Signer #1 certificate SHA-256 digest` 与 Release 说明中公布的证书指纹比对，一致即为官方构建。

## 已知限制

- OPPO、一加、realme（ColorOS）手机即使设为「完全允许后台行为」，系统仍可能把知序的提醒推迟到下次打开知序时送达；请在「提醒检查」中打开「用系统日历再提醒一次」。该功能取决于手机自带的日历应用，Google 日历等不响本地日历的提醒。
- 公网 HTTPS 自动证书尚未使用真实域名验证。
- 后端镜像提供 linux/amd64 与 linux/arm64，arm64 只在原生 arm64 云环境中验证；具体 NAS 型号尚未验证。
- AI 对话模式尚未开放，当前为本地指令助理；附件目前只有选择入口，暂不支持读取和总结。统计页「知行对你的了解」将在 AI 对话开放后启用。
- Android 12L 及以下，冷启动时的系统启动窗口不跟随所选主题（应用内主题不受影响）。

## 路线图

| 版本 | 内容 |
|---|---|
| v2.1 | 自建后端部署套件、多设备同步与冲突确认、六套主题 |
| v2.1.1 | v2.1 收尾修复：首次启动选择、账号数据隔离、计划提醒与通知、地图选点、计划类型、统计「我的节奏」 |
| v2.1.2 | 闹钟式提醒与状态栏胶囊、提醒检查与系统日历兜底、后端 arm64 镜像 |
| v2.1.3 | 修复：计划结束后免打扰不自动关闭、计划的免打扰压掉知序自身提醒；长计划不再在约 6 小时处中断 |
| v2.2.0 | 新增：日常记录（小日记/心情标签/离线同步/Markdown 导出）、插件目录规范与多第三方来源安全隔离、通用容器构建与 ColorOS 监听加固 |
| v2.5.0 | 新增：Web 个人数字站与开源插件 PR 收录校验、唯一主设备与 `oriva://connect` 随时扫码入网、设备活跃心跳保活与 ISO 时区契约、全端秒级分心可解释性与细节打磨（含下线内置 `force-blocker` 插件） |
| v2.6.0 | 新增：跨端通用插件存储同步（`plugin_records`/`user_plugins`）、Web 沙箱与双向商店、官方「每日轻单」插件、全仓去 `PlanLock` 品牌收口、今日页每日记录内联随记、插件平滑更新过渡与双端 UX 精修 |
| v2.7.0 | 安全与工程加固：实例公钥签名绑定与无损换域名迁移证明（Flyway `V12`）、账号/游客命名空间严格隔离与连接切换 `writerFence` 并发防重、LegacyBridge 签名校验与单次消费原子加固、`oriva-*.p12` 插件证书对齐、日记软删 ACK 回执修复、六大核心文件模块化拆仓、去除备用密码冗余锁与提醒/设备展示细节收口 |
| v2.8.0 | 鉴权 SSE 实时推送与版本检测（`build-info` + `/api/v1/client/release`）、4b 新设备登录审批与设备审计（主设备管理、ECDSA PoP、宿主机应急审批）、跨端回收站（30 天保留、防复活墓碑、闹钟免打扰对齐）、部署与 ECDSA P-256 域名迁移向导、Android `.pljs` 的 `isolatedProcess` 双槽位 QuickJS 沙箱与外部 DEX 退场 |
| 之后 | iOS |
| v3.0 | AI 内核：在你自己的后端上理解你的习惯，生成可迁移的个人档案（暂缓） |

## 参与贡献

欢迎提交 Issue 与 Pull Request。提交代码前请确保 Android 单测与 lint、后端 `mvn clean verify` 通过；涉及界面的改动请附截图。

## 许可证

项目代码以 [MIT License](LICENSE) 开源。第三方组件保留各自许可：嵌入的 QuickJS 为 MIT；理念词字体 Ma Shan Zheng 子集遵循 SIL Open Font License 1.1（见 `android/app/src/main/assets/licenses/zhixu_motto_OFL.txt`）；其余依赖遵循各自的许可证。
