# 樱桃网关

樱桃网关是一个原生 Kotlin Android 应用：把 **WorkBuddy（国内 / 国际）**、**TRAE**、**Raccoon（商汤）** 四个渠道的账号接入、每日签到与模型目录同步，和一个**仅监听本机**的 OpenAI 兼容网关整合在一起。

- 包名：`com.all.yt`
- 开源协议：[GPL-3.0](LICENSE)
- 开源地址：https://github.com/yintaozhou1/yingtao2api_android
- UI 组件库：[Glasmio](https://github.com/NEORUAA/Glasmio) 0.1.7

## 目录

1. [功能特性](#1-功能特性)
2. [支持渠道](#2-支持渠道)
3. [环境要求](#3-环境要求)
4. [正式版下载](#4-正式版下载)
5. [构建](#5-构建)
6. [使用指南](#6-使用指南)
7. [本地网关 API](#7-本地网关-api)
8. [项目结构](#8-项目结构)
9. [设计说明](#9-设计说明)
10. [隐私与安全](#10-隐私与安全)
11. [第三方组件](#11-第三方组件)
12. [贡献](#12-贡献)
13. [许可证](#13-许可证)

## 1. 功能特性

- **四渠道账号接入**：系统浏览器授权、本机回环回调、本地登录页（扫码 / 短信 + 滑块）与 Token 粘贴导入。
- **账号管理**：同渠道多账号；刷新账号信息与额度；复制/删除；重新登录提示。
- **每日签到**：单账号签到、渠道批量签到；Raccoon 每日积分通过逐个滑块验证领取。签到结果记在本机，当天不再重复请求上游。
- **模型目录**：按渠道同步模型、启用/停用单个模型、按渠道全选/反选（默认按白名单模型生效）。
- **本地 OpenAI 兼容网关**：`/v1/chat/completions`、`/v1/responses`、`/v1/models`、`/health`；流式 SSE 与非流式；工具调用；超时与重试；本地响应缓存。
- **多账号路由**：轮询 / 最少使用；会话粘性（成功后绑定实际服务账号，失败自动解绑并切号）；限流/额度冷却；向上游传递稳定的 `prompt_cache_key`。
- **日志**：调用、操作、错误、系统四类日志；调用卡片直接展示首字延迟、输入/输出 Token、缓存命中率、总耗时与 TPS。
- **保活**：前台服务常驻通知、悬浮窗、电池优化白名单引导。

## 2. 支持渠道

| 渠道 | 渠道 ID | 登录方式 | 备注 |
| --- | --- | --- | --- |
| WorkBuddy 国内版 | `buddy` | 系统浏览器授权（`state` 轮询）；粘贴 Token | 账号信息、额度、签到、模型目录、对话 |
| WorkBuddy 国际版 | `workbuddy` | 系统浏览器授权（`state` 轮询）；粘贴 Token | 独立产品域名与请求头 |
| TRAE | `trae` | 系统浏览器授权 + 本机回环回调；粘贴 Token | v5 对话与 legacy 回退；签到；多客户端身份模型目录 |
| Raccoon（商汤） | `raccoon` | 应用内置本地登录页：微信扫码 / 手机号短信 + 阿里云滑块 | 每日积分需滑块验证；一次性桌面奖励 |

Token 粘贴支持凭据 JSON（含嵌套字段）、查询串、多行 `key: value`、双 JWT、单 JWT。

## 3. 环境要求

| 项目 | 要求 |
| --- | --- |
| 系统 | Android 13（API 33）及以上 |
| 架构 | `arm64-v8a` |
| 目标 / 编译 SDK | `targetSdk 37` / `compileSdk 37.1` |
| 签名 | APK Signature Scheme v3（v1 / v2 / v4 关闭） |
| 界面 | Glasmio 0.1.7（不额外引入 UI 组件库） |

## 4. 正式版下载

正式签名版本统一发布在 [Releases](https://github.com/yintaozhou1/yingtao2api_android/releases) 页面。

- 正式包仅提供 `arm64-v8a`，使用 APK Signature Scheme v3 签名（仅 v3），并按 16 KB 页对齐。
- 正式包与测试/调试包签名不同，覆盖安装前请先卸载旧版本。
- 具体版本号与文件名以 Releases 页面所列为准，本文档不逐一列出。

## 5. 构建

需要 JDK 21、Python 3（构建时生成图标资源）、Android SDK（`platforms;android-37.1`、`build-tools;37.0.0`）与 Gradle Wrapper 9.6.0。无需 NDK/CMake，Glasmio 的 JNI 使用预编译库 `app/src/main/jniLibs/arm64-v8a/libglasmio_liquid_menu_sdf.so`。

```bash
export JAVA_HOME=/path/to/jdk-21
export ANDROID_HOME=/path/to/android-sdk
export PATH="$JAVA_HOME/bin:$PATH"
./gradlew :app:assembleDebug
```

- 离线构建可追加 `--offline`（需要已缓存依赖）。
- ARM64 容器若不能运行 AGP 自带 AAPT2，可追加 `-Pandroid.aapt2FromMavenOverride="$ANDROID_HOME/build-tools/37.0.0/aapt2"`，指向本机可运行的 AAPT2。
- 本地回归测试：`./gradlew :app:testDebugUnitTest`。
- Release 构建：`./gradlew :app:assembleRelease`（启用 R8）。
- 输出路径：`app/build/outputs/apk/debug/app-debug.apk`、`app/build/outputs/apk/release/app-release-unsigned.apk`。
- 自行分发时，请对 APK 执行 16 KB 页对齐（`zipalign -P 16 4`）并仅使用 v3 签名。

## 6. 使用指南

1. **授予权限**：在「设置」中授予通知权限；按需开启电池无限制与悬浮窗权限。
2. **登录渠道**：打开「网关」页，选择渠道登录，或粘贴 Token 导入。登录成功后会自动获取账号信息并同步模型。
3. **管理模型**：在「模型」页启用/停用各渠道模型；网关固定按已启用（白名单）模型暴露。
4. **启动网关**：回到「主页」点击「启动网关」。默认监听 `127.0.0.1:7799`，端口可在「主页 → 接入信息 → 网关端口」点击修改。
5. **调用**：把 `http://127.0.0.1:7799/v1` 作为 Base URL，配合本地密钥（默认关闭，可在「主页 → 接入信息 → 本地密钥」栏开启或随机生成）调用。
6. **日志与签到**：在「日志」页查看调用与操作记录；在「网关」页执行单账号/批量签到。

## 7. 本地网关 API

### 鉴权

- 本地密钥关闭时无需鉴权。
- 开启后，使用 `Authorization: Bearer <本地密钥>` 或 `x-api-key: <本地密钥>`（密钥为 7 位）。

### 端点

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/health` | 存活检查 |
| GET | `/v1/models` | 当前可用模型列表 |
| POST | `/v1/chat/completions` | OpenAI Chat Completions |
| POST | `/v1/responses` | OpenAI Responses |

同时提供去掉 `/v1` 的别名：`/models`、`/chat/completions`、`/responses`。

### 模型 ID

使用 `<渠道 ID>/<模型 ID>`，例如：

```text
buddy/<model>
workbuddy/<model>
trae/<model>
raccoon/<model>
```

也支持唯一的裸模型 ID；重名时请使用带渠道前缀的完整 ID。

### Chat Completions

支持 `model`、`messages`、`stream`、`tools`、`tool_choice`、`max_tokens` / `max_completion_tokens`、`temperature`、`top_p`、`stop`、`reasoning_effort`、`prompt_cache_key` 等字段。流式响应为标准 SSE（`data: {...}`，以 `data: [DONE]` 结束）。

```bash
curl http://127.0.0.1:7799/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -H 'Authorization: Bearer <本地密钥>' \
  -d '{
    "model": "raccoon/<model>",
    "stream": false,
    "messages": [
      {"role": "user", "content": "你好"}
    ]
  }'
```

### Responses

支持 `instructions`、`input`（字符串或 item 数组）、`stream`、`tools`、`tool_choice`、`max_output_tokens` 等字段。

- 不支持 `previous_response_id`。
- `text.format.type` 仅支持 `text`，其他格式返回 400。

```bash
curl http://127.0.0.1:7799/v1/responses \
  -H 'Content-Type: application/json' \
  -H 'Authorization: Bearer <本地密钥>' \
  -d '{
    "model": "trae/<model>",
    "stream": false,
    "instructions": "You are a helpful assistant.",
    "input": "你好"
  }'
```

## 8. 项目结构

```text
app/src/main/java/com/all/yt/
  CherryApp.kt                 Application 入口
  MainActivity.kt              五页导航与全局操作编排
  LoginActivity.kt             浏览器授权 / 回环回调 / Token 导入
  RaccoonClaimActivity.kt      Raccoon 滑块验证 WebView
  data/                        数据模型、Keystore 加密、Token 识别、状态仓库
  net/                         HTTP/SSE、四渠道协议、本地网关、本地回调服务
  service/                     前台服务、通知、悬浮窗
  ui/                          Glasmio 页面与组件
app/src/main/assets/           二维码库、Raccoon 登录/滑块页、TRAE v5 模板
app/src/main/jniLibs/          预编译 Glasmio JNI 库（arm64-v8a）
app/proguard-rules.pro         R8 keep 规则
third_party/glasmio/           Glasmio 0.1.7 完整源码（Apache-2.0）
```

主要代码入口：

| 功能 | 文件 |
| --- | --- |
| 渠道协议 | `net/WorkBuddyApi.kt`、`net/TraeApi.kt`、`net/TraeV5.kt`、`net/RaccoonApi.kt` |
| 本地网关 | `net/GatewayServer.kt`、`net/Sse.kt` |
| 状态与持久化 | `data/AppRepository.kt`、`data/Models.kt` |
| Token 安全 | `data/SecretStore.kt`、`data/TokenImport.kt` |
| 本地登录服务 | `net/LoopbackCallbackServer.kt`、`net/RaccoonLoginServer.kt` |
| 前台服务 | `service/GatewayService.kt` |

## 9. 设计说明

- Token 使用 Android Keystore 中的 AES-256-GCM 密钥加密后写入应用私有 `SharedPreferences`；加解密失败不会覆盖已有密文。
- 网关只绑定 `127.0.0.1`，请求有行/头/体上限与有界线程池；已向客户端输出流式内容后不换账号重放。
- SSE 聚合支持多行 `data:` 帧；缺少 `finish_reason` / `[DONE]` 的截断流按错误处理。
- 同账号 Token 刷新、同渠道模型同步均做并发单飞；本地数据清空通过代际校验防止旧任务回写。
- 路由策略支持轮询与最少使用；可选会话粘性与本地非流式响应缓存。

## 10. 隐私与安全

- 不包含遥测、统计 SDK 或自动更新器。
- 网关仅监听本机回环地址，不对外网开放。
- 日志、模型缓存与设置写入应用私有目录；`allowBackup=false`，不参与云备份与设备迁移。
- 复制 Token、本地密钥等敏感内容时，在 Android 13+ 设置剪贴板敏感标记。
- 本仓库不包含任何账号、Token、Cookie、签名证书或 keystore；`.gitignore` 已排除构建产物、签名材料与本地配置文件。

## 11. 第三方组件

- **Glasmio 0.1.7** — Apache-2.0，源码位于 `third_party/glasmio/`。
- **qrcode-generator 1.4.4** — MIT，位于 `app/src/main/assets/qrcode.js`。
- **阿里云滑块验证** — 仅在 Raccoon 登录/领取流程中由页面加载。
- 更多声明见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

## 12. 贡献

欢迎提交 Issue 或 Pull Request。提交前请确认：

- 不包含任何账号凭据、Token、签名证书、keystore 或构建产物；
- 不新增四渠道之外的渠道或扩展 API base；
- 不引入 Glasmio 之外的 UI 库；
- 改动后至少通过 `:app:compileDebugKotlin` 与 `:app:assembleDebug`。

## 13. 许可证

本项目基于 [GPL-3.0](LICENSE) 许可发布。
