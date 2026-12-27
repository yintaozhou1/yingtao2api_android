# Third-party notices

This project is licensed under **GPL-3.0** (see `LICENSE`). The following third-party
components are used or referenced. Their own licenses continue to apply to their
respective code and assets.

## Glasmio

- Project: https://github.com/NEORUAA/Glasmio
- Version: `0.1.7`
- License: Apache License 2.0 (`third_party/glasmio/LICENSE`)
- Usage: the entire Android UI component layer (`glasmio-core`, `glasmio-glass`,
  `glasmio-ui`, `glasmio-scaffold`, `glasmio-preference`, `glasmio-icons`).
- Vendored source: `third_party/glasmio/` (including its `LICENSE` and
  `THIRD_PARTY_NOTICES.md`).
- Build adaptation: `glasmio-glass/build.gradle.kts` disables the CMake external native
  build so this repository can build on an ARM64 Linux host. The JNI fast path is
  compiled from the unmodified Glasmio source file
  `third_party/glasmio/glasmio-glass/src/main/cpp/liquid_menu_sdf.cpp` and packaged as
  `app/src/main/jniLibs/arm64-v8a/libglasmio_liquid_menu_sdf.so`. The Kotlin reference
  implementation in Glasmio remains available as the fallback.

## TRAE agent-v5 对话协议（移植）

- Protocol reference: https://github.com/magpie-community/plugins
  (`@magpie-community/opencode-trae-auth` 的 `v5bridge.mjs` / `v5template.json`)
- License: MIT — Copyright (c) 2026 magpie-community contributors
- Ported to Kotlin in `app/src/main/java/com/all/yt/net/TraeV5.kt` and
  `app/src/main/assets/trae_v5_template.json`; TypeScript adaptation reference:
  `dingminhua/dsh-connect-trae` `src/agent-v5.ts` (MIT).
- `app/src/main/java/com/all/yt/net/TraeBilling.kt` / `TraeUsage.kt` 参考同仓库
  `packages/trae/index.mjs` 的 `recordOf` / `turnBilling` / `tokensOf`：v5 回合按
  `turn.user_message_id` 读取结算记录 `/api/v1/commercial/get_session_usage`，以及解析
  `token_usage` 的 Anthropic 风格缓存字段（MIT，版权同上）。
- Permission is hereby granted, free of charge, to any person obtaining a copy of this
  software and associated documentation files (the "Software"), to deal in the Software
  without restriction, including without limitation the rights to use, copy, modify,
  merge, publish, distribute, sublicense, and/or sell copies of the Software, and to
  permit persons to whom the Software is furnished to do so, subject to the following
  conditions: The above copyright notice and this permission notice shall be included in
  all copies or substantial portions of the Software. THE SOFTWARE IS PROVIDED "AS IS",
  WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE
  WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT.
  IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR
  OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
  OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.

## qrcode-generator

- Project: https://github.com/kazuhikoarase/qrcode-generator
- Version: `1.4.4` (bundled as `app/src/main/assets/qrcode.js`)
- License: MIT
- Copyright (c) 2009 Kazuhiko Arase
- Permission is hereby granted, free of charge, to any person obtaining a copy of this
  software and associated documentation files (the "Software"), to deal in the Software
  without restriction, including without limitation the rights to use, copy, modify,
  merge, publish, distribute, sublicense, and/or sell copies of the Software, and to
  permit persons to whom the Software is furnished to do so, subject to the following
  conditions: The above copyright notice and this permission notice shall be included in
  all copies or substantial portions of the Software. THE SOFTWARE IS PROVIDED "AS IS",
  WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE
  WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT.
  IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR
  OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
  OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.

## dsh-get-it-for-free

- Project: https://github.com/hulibuld/dsh-get-it-for-free
- License: MIT + NO CLAUDE (MITNC-1.0), see the upstream repository `LICENSE`.
- Usage: protocol and channel behavior reference for WorkBuddy (domestic/international),
  TRAE, Raccoon (SenseTime), and the local OpenAI-compatible gateway. No upstream source
  files are vendored in this repository; the implementation in `com.all.yt` is an
  independent Kotlin port of the documented endpoints and request/response fields.

## AndroidX / Jetpack Compose / Kotlin

Transitive dependencies of Glasmio and this app retain their respective licenses
(Apache-2.0, BSD, or their own terms). They are not re-licensed by this project.
