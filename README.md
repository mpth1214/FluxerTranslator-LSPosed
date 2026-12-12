# Fluxer 翻译注入模块 (LSPosed)

针对 **Fluxer** (`com.fluxer`) 的注入式**按需翻译**模块：不实时翻译任何消息，
**直接点击消息气泡即可翻译那一条**，对话框里原文在上、译文在下。日常聊天零开销、不卡顿。

> 当前工作模式：**点击消息翻译（on-demand）**，由模块内置的无障碍服务识别你点的位置。
> 历史版本曾做全量实时翻译（native SSL/zstd hook），已默认关闭，代码保留在
> `HookEntry.REALTIME_TRANSLATION` 开关后，需要时可改回 `true`。

> **无障碍服务不再请求「触摸浏览」(touch exploration) 模式。** 触摸浏览会把普通触控改成
> 「单击=聚焦、双击=激活」，导致屏幕无法正常操控。本版仅用 `FLAG_INCLUDE_NOT_IMPORTANT_VIEWS`
> 读取 Flutter 语义节点，点按翻译照常工作，但屏幕交互与未开启无障碍时完全一致——
> 单击即生效，不抢焦点、不出现无障碍高亮框。

> **翻译弹窗已重做为 Fluxer 风格的自定义卡片**，配色与 Fluxer 一致（蓝紫 `#5865F2` 强调色、
> 圆角卡片、原文/译文分区）。支持 **白天 / 黑夜** 两套主题，夜色配色用 Fluxer 同款
> `#2B2D31/#313338` 深灰蓝。弹窗单例管理，连续点多条消息不会堆叠多个窗口。
>
> **主题两种改法：**
> 1. 弹窗标题栏右侧的圆形按钮即主题切换键，按 `跟随系统 → 白天(AUTO/☀) → 黑夜(☾) → …`
>    循环。点击后**立即以新主题重建当前弹窗**（内容不变）、弹出提示，并写回模块设置，
>    下次打开或重启后依然保持。
> 2. 设置页「弹窗主题」Spinner 同样可选「跟随系统 / 白天模式 / 黑夜模式」。

## 屏幕悬浮开关：随时开关翻译 ✅（本次新增）

开启无障碍服务后，屏幕右上角会出现一个 **「翻译 ON / 翻译 OFF」** 悬浮按钮：

- **点一下**即可在「开启 / 关闭」之间切换，**立即生效**，不用进设置页、不用重启 Fluxer。
- 按钮**可拖动**，可放到屏幕任意边缘，避免挡住消息。
- **只在 Fluxer 里显示**：进入 Fluxer 自动出现，回到桌面/切到其他 App 自动隐藏，不会在桌面或其他应用上挡视线。
- **关闭时**：点消息气泡不会翻译、不会弹译文框；Fluxer 自带的「翻译」菜单也不再被拦截（恢复原行为）。
- **开启时**：一切恢复原样，点哪条翻哪条。
- 开关状态会写入模块设置并持久保存，重启后依然保持；设置页也新增了同名复选框，两处状态同步。

实现要点：

| 位置 | 改动 |
|---|---|
| `FloatingSwitch.java`（新增） | 用 `TYPE_ACCESSIBILITY_OVERLAY` 画可拖动按钮，点击切换 `Config.setEnabled()` |
| `ForegroundWatcher.java`（新增） | hook Fluxer 的 `Activity.onResume/onPause`，广播前后台状态，控制悬浮开关显隐 |
| `Config.setEnabled(boolean, Context)`（新增） | 即时更新内存值 + 写入 `enabled` 首选项，供注入进程经 `XSharedPreferences` 读取 |
| `FluxerA11yService` | 仅在 Fluxer 前台时显示/隐藏悬浮开关；关闭态跳过翻译；抑制误触；销毁时移除窗口 |
| `SingleMessageTranslate` | 关闭态不再劫持 Fluxer 内置翻译外链 |
| `SettingsActivity` | 保存时不再强制写死 `enabled=true`，新增同步复选框 |

> 悬浮开关依赖无障碍服务承载窗口（`TYPE_ACCESSIBILITY_OVERLAY`）。因此需先按下方步骤开启「Fluxer 点按翻译」无障碍服务；仅用长按菜单入口而不开无障碍时，可用设置页的「启用翻译」复选框控制。

## 为什么不能用普通的 `TextView.setText` hook

Fluxer 是 **Flutter** 应用，聊天列表由 Flutter 引擎用 Skia 直接绘制，文本从不经过
Android 的 `TextView`。因此常规的 Xposed `setText` hook 看不到任何聊天内容。

真正可行的注入点是**进程内解密后的 WebSocket 明文**：

1. Fluxer 的 Gateway 是 JSON WebSocket（`{"op":0,"t":"MESSAGE_CREATE","d":{...}}`）。
2. 官方客户端默认使用 `?compress=zstd-stream&stream=1`，服务端返回 zstd 压缩的二进制帧。
3. 本模块在 `libflutter.so` 里按特征码定位并 inline hook BoringSSL 与 zstd 函数：
   - 通过 `dl_iterate_phdr` 取 `libflutter.so` 加载基址，`shadowhook_hook_func_addr(base + 偏移)` hook `SSL_read` / `SSL_write` / `SSL_peek`；
   - 关键是 hook `libzstd.so!ZSTD_decompressStream` 的**解压输出端**：Dart 即将读取的明文已在 `out->dst[0..pos]`，
     直接定位 `MESSAGE_CREATE` / `MESSAGE_UPDATE` 的 `d.content`，调翻译接口后**原地改写明文**（无需重新压缩、不改变帧边界）。

整条链路全部在目标进程内完成，不需要代理、不需要改 hosts、不需要信任用户 CA。

## 翻译行为说明（当前：点气泡翻译）

模块**不会自动翻译任何消息**。收到新消息、打开频道、滚动历史记录时，界面与未安装模块
时完全一致——没有网络翻译请求，也没有 native TLS/zstd hook 带来的开销，因此不会卡顿。

### 一次性准备：开启无障碍服务

Fluxer 的消息由 Flutter/Skia 自绘，气泡不是普通 Android 控件，只有系统无障碍节点树
才知道"屏幕上某个坐标对应哪条消息"。所以本模块内置了一个无障碍服务来实现点按定位：

1. 打开本模块的 App（设置页），点 **「开启无障碍服务」**；
2. 在系统设置里找到 **「Fluxer 点按翻译」**，打开开关；
3. 回到 Fluxer 即可。（LSPosed 模块同样要启用并勾选 `com.fluxer` 作用域。）

### 使用：点哪条翻哪条

- 在聊天里**轻点任意一条消息** → 模块识别你点的那条消息，弹出「翻译结果」对话框：
  **原文在上、译文在下**，可点「复制译文」。
- 也可以沿用 App 自带入口：长按消息 →「翻译」→ 选翻译站点 →「访问网站」，模块会拦截并弹同样的框。

翻译在后台线程执行并带 LRU 缓存，同一条消息只翻一次，只在手动点按时运行，平时零开销。

> 说明：Fluxer 点消息本身可能顺带打开用户资料页，翻译对话框会以浮层盖在其上；
> 关闭对话框后返回聊天即可。由于 Flutter 自绘界面无法在气泡上直接显示译文，
> 译文以原生对话框呈现，已渲染的气泡本身不会改变。

### 想翻译整段历史记录？

历史消息来自本地 SQLite 缓存、不经过网络 hook，逐条长按效率较低。想批量处理时，
用 `tools/translate_history.py` 直接把译文写回数据库（见下方「常见问题」）。

## 常见问题：为什么历史聊天记录没翻译？

模块只处理**网络链路里流动的数据**。Fluxer 有两条消息通道：

| 消息 | 数据路径 | 是否翻译 |
|---|---|---|
| 别人刚发的实时消息 | gateway WebSocket → zstd 流 → 模块 hook | ✅ 实时翻译 |
| 打开频道看到的历史消息 | 本地 SQLite 缓存（`app_flutter/fluxer.sqlite`），gateway `mode=cache` | ❌ 不走网络，hook 看不到 |

历史消息是从本地数据库直接渲染的，不经过 TLS/zstd，所以再强的网络 hook 也覆盖不到。
解决方式是**在数据层批量翻译缓存**：`tools/translate_history.py` 会把英文 `content`
按 Fluxer 自带的译文格式写回数据库：

```
<译文>\n〔原文〕<英文原文>
```

Fluxer 渲染时会自动显示"译文 + 原文"（与它内置翻译功能同款格式），无需改 hook。

用法（PC 上执行，需 adb root + 可访问 Index-Translate）：

```bash
python tools/translate_history.py recent 300   # 翻译最近 300 条里的英文
python tools/translate_history.py all           # 翻译全部英文（较慢）
```

脚本会自动：force-stop Fluxer（避免 WAL 冲突）→ 拉取数据库 → 翻译写回 →
push 回去并重启。也可以在 LSPosed 设置里随时调整实时翻译的目标语言/引擎。

> 注：模块也实现了 REST 响应（`GET /messages`，chunked+gzip JSON）的翻译，
> 覆盖"缓存未命中、从网络补拉历史"的场景；但从缓存渲染的消息仍需上面的工具处理。

### 默认翻译引擎：B站 Index-Translate

默认引擎用的是 **B站公开的免费翻译 API**（`https://index-translate.bilibili.com/v1`），
开源项目 [Index-Translate](https://github.com/bilibili/Index-Translate) 提供的 OpenAI 兼容端点：

- **完全免费、无需注册、无需 API Key**，国内网络直连，无每日字符配额；
- 基于 35B AI 翻译模型，质量优于传统统计翻译，支持 150+ 语言；
- 模块以 `chat/completions` POST 调用，system 提示词要求只输出译文，再解析 `choices[0].message.content`。

引擎链设计：**任何引擎失败都会自动回退**——即使设置里残留旧的 `mymemory`/`google`，
配额耗尽或不可达时也会自动切到 Index-Translate，不需要手动改设置。

> 可选引擎 MyMemory 免费版按 IP 限制每日额度（约 5000 字符，用完返回 429 且 `Retry-After: 86400`）。
> 已被降级为备用，配额耗尽时模块会记录 `translation quota exhausted (429); cooling down` 并立即回退，
> 不会卡住或崩溃。历史工具同样以 Index-Translate 为主、MyMemory 为辅。
>
> 如需完全自控，可在设置里选**自定义接口**，填入自己的翻译服务
> （支持 `{q}`/`{sl}`/`{tl}` 占位符，返回纯文本或含 `translatedText` 的 JSON）。

## 目录结构

```
FluxerTranslator/
├── app/src/main/java/com/fluxer/translator/
│   ├── HookEntry.java          # Xposed 入口，仅注入 com.fluxer；安装点击广播 + 外链拦截 hook
│   ├── SingleTapTranslate.java # hook 轻点坐标，广播给无障碍服务（点气泡翻译的触发端）
│   ├── FluxerA11yService.java  # 无障碍服务：读语义树→匹配点击坐标→翻译→弹窗（原文上/译文下）
│   ├── SingleMessageTranslate.java # 拦截 App 内置「翻译」外部链接，兼容菜单入口
│   ├── TranslationBridge.java  # 翻译引擎（Index-Translate / MyMemory / Google / 自定义）+ LRU 缓存
│   ├── Config.java             # 通过 XSharedPreferences 读取设置
│   ├── SettingsActivity.java   # 设置界面
│   ├── NativeBridge.java       # JNI 门面（仅实时模式使用，当前不加载）
│   └── ...（下方 cpp 均为历史实时模式，当前默认不启用）
├── app/src/main/cpp/           # 历史实时翻译实现，保留但默认不安装
│   ├── native_lib.cpp          # shadowhook 安装 SSL_read/SSL_write/zstd hook + JNI 入口
│   ├── gateway.cpp             # WS 帧解析、JSON content 替换、帧重建
│   └── gateway.h
├── app/src/main/res/xml/
│   └── accessibility_service_config.xml  # 无障碍服务配置（仅监听 com.fluxer）
└── app/src/main/assets/xposed_init
```

## 编译

需要 **Android Studio (Hedgehog 及以上)**、Android SDK 35 与 NDK（CMake 3.22.1）。

1. 用 Android Studio 打开 `FluxerTranslator/` 目录。
2. 等待 Gradle 同步（会拉 `de.robv.android.xposed:api:82` 与
   `com.bytedance.android:shadowhook:1.0.9` Prefab 包）。
3. `Build > Make Module 'app'`，产出：
   `app/build/outputs/apk/debug/app-debug.apk`

命令行（已配置 Android SDK/NDK 时）：

```bash
./gradlew :app:assembleDebug
# 或
./gradlew :app:assembleRelease
```

`local.properties` 里的 `sdk.dir` 指向本机 SDK；换机器时改成自己的路径即可。
Gradle wrapper 默认使用腾讯云镜像下载 Gradle 8.7，离线时也可替换为本地 zip。

### 本机编译验证结果（2026-12-11）

已用以下工具链真实构建通过：

| 组件 | 版本 |
|---|---|
| JDK | Temurin 17.0.21.1 |
| Gradle | 8.7 |
| AGP | 8.5.2 |
| Android SDK Platform / Build-tools | 35 / 35.0.0 |
| NDK | 26.3.11579264（AGP 另自动安装 26.1.10909125） |
| CMake | 3.22.1 |

- `BUILD SUCCESSFUL`：`assembleDebug`、`assembleRelease` 均通过。
- C++ 层已为 `arm64-v8a` 与 `armeabi-v7a` 两个 ABI 实际编译进 `.so`。
- 产物：`app/build/outputs/apk/debug/app-debug.apk`（已签名）、
  `app/build/outputs/apk/release/app-release-unsigned.apk`（未签名，安装前需自行签名）。
- APK 校验：包含 `assets/xposed_init`、`classes*.dex`、
  `lib/{arm64-v8a,armeabi-v7a}/libfluxer_translator.so`、`libshadowhook.so`、`libc++_shared.so`；
  manifest 中 `xposedmodule=true`、`xposedminversion=82`、`xposedscope=com.fluxer` 均已写入；
  `libfluxer_translator.so` 导出 JNI 符号 `Java_com_fluxer_translator_NativeBridge_nativeInit`。

> 编译验证只覆盖到产物结构层面；真正的 hook 是否命中，仍需在有 LSPosed 的实机上按下方方法用 logcat 确认。

### 实机验证结果（一加 13T / Android 16 / ReSukiSU + LSPosed 2.2.1）

已在实际设备上安装、激活模块并勾选 `com.fluxer` 作用域，验证结论：

- **模块注入成功**：`LSPosedFramework: FluxerTrans injecting into com.fluxer`、native 层 `nativeInit` 正常执行。
- **修复了一个真实运行时崩溃**：Android 16 上 `attachBaseContext` 并未声明在 `Application` 类中，
  原代码 `findAndHookMethod(Application.class, ...)` 抛 `NoSuchMethodError`，
  导致模块从未初始化。现已改为 hook `ContextWrapper` 并过滤 `Application` 实例。
- **stripped libflutter.so 的 BoringSSL 已按特征码定位成功**（见下节），
  地址 hook 全部 `err=0 (OK)` 安装成功，SSL_read/SSL_write 已能抓到**解密后的明文**。
- **系统库兜底**：`libssl.so`、`stable_cronet_libssl.so` 的 SSL_read/SSL_write 也能 hook，
  带翻译期间递归保护；但网关流量走的是 libflutter 内置 BoringSSL。
- **zstd hook**：`libzstd.so!ZSTD_decompressStream` 实机仅被调用 1 次，
  网关消息未走系统 zstd（Dart 静态内联了解压），此路径对当前版本无效。

### 在 stripped libflutter.so 中按特征码定位 BoringSSL（已完成）

目标 `libflutter.so` 完全 stripped，动态符号表无 `SSL_read/SSL_write`。
用三层特征交叉定位，全部经真机地址 hook + dump 明文验证：

1. **特征码锚点**：`ERR_put_error` 调用中 `mov w1, #0x42`（ERR_LIB_SSL=66）。
   扫描全 .text 得到 20 个函数，落在 BoringSSL 簇 `0x6f0000–0x6f4000` 的 4 个。
2. **函数边界**：解析 `.eh_frame_hdr` 得到 34420 个 FDE 函数起始地址（`.lspd/funcstarts.txt`），
   用于把每条 `bl` 指令归属到函数。
3. **调用者交叉验证**：扫描所有 `bl` 到目标函数的指令（`.lspd/find_callers.py`），
   在 Dart `SSLSocketFilter`（约 `0x877300`）中确认参数形态 `(SSL*, buf, num)`。

最终函数表（ELF 虚拟地址，运行时 = `libflutter.so base` + 偏移）：

| 函数 | 偏移 | 验证依据 |
|---|---|---|
| `SSL_read` | `0x6f0ee4` | hook 后 dump 出明文 `HTTP/1.1 101`、WS 帧、明文 JSON |
| `SSL_peek` | `0x6f172c` | Dart SSLSocketFilter `bl` 调用点 `0x87745c/0x8774b8` |
| `SSL_write` | `0x6f3f88` | hook 后 dump 出明文 `PUT /events`、`{"events":...}` |
| `SSL_get_error` | `0x6f1824` | 调用点 `0x8777ec` |
| `ERR_put_error` | `0x6b6368` | 865 处调用，定位锚点 |
| BIO write（TLS 记录层） | `0x6a91a8` | dump 出 `16 03 01`(ClientHello)、`17 03 03`(app data) 密文，非 SSL_write |

辅助脚本（在 `.lspd/`）：`find_callers.py`（扫描 bl 调用者）、`find_ssl_funcs.py`（ERR_LIB_SSL 特征码扫描）。

- **网关数据格式（实测）**：WebSocket 二进制帧 `82 <len>` 后跟 zstd 帧，
  magic `28 b5 2f fd`；例如 `82 33 28 b5 2f fd 00 20 50 01 00 7b 22 64 22...`
  解压后为 `{"d":{"heartbeat_interval":41250},"op":10}`。
### 翻译注入点：hook zstd streaming 的解压输出端（已打通 ✅）

关键发现：Fluxer gateway 用的是 **有状态的 zstd streaming**（`compress=zstd-stream&stream=1`），
单个 WS segment 不是独立 zstd 帧（首块 `last_block=0`），因此 `ZSTD_findFrameCompressedSize` 会报
"Src size is incorrect"，SSL_read 层逐帧解压不可行。Dart 通过 `libzstd.so!ZSTD_decompressStream`
流式解压，magic 只在首包出现。

最终方案（在 `native_lib.cpp` 的 `proxy_ZSTD_decompressStream`）：
- 让原函数照常解压，Dart 即将读取的**明文已位于 `out->dst[0..pos]`**；
- 只要本次调用新增字节（`pos` 增大）且不在自身 HTTP 客户端内（`!g_in_translation`），
  就把这段明文交给 `fluxer::translate_decompressed()`，在其中定位 `MESSAGE_CREATE` / `MESSAGE_UPDATE`
  的 `d.content`，调 JNI → Java `TranslationBridge.translate()` 翻译，**直接改写 `out->dst`**。
- 因为改的是 Dart 即将读取的明文，**无需重新压缩**，也不改变 WS 帧边界——这是最干净的注入点。
- `dlopen libzstd.so` 用短名会失败（模块 so 不在 app 的 nativeLibraryDir 搜索路径）；
  通过 `dl_iterate_phdr` 从进程已加载库中解析出绝对路径再 `dlopen` 解决。

两个配套修复：
1. **NetworkOnMainThreadException**：zstd hook 在 Dart UI 线程触发，`HttpURLConnection` 不能在主线程执行。
   改为把网络请求提交到后台单线程池，native 侧用 `Future.get(timeout)` 同步等待（保持 JNI 同步语义）。
2. **翻译引擎可达性与配额**：`translate.googleapis.com` 国内不可达；`api.mymemory.translated.net`
   虽可达但免费额度按 IP 每天约 5000 字符，耗尽后 429 且 24 小时才恢复。
   现默认改用 B站 Index-Translate 免费 API（免密钥、国内可达、无配额），并保留
   Index-Translate → MyMemory → Google 多级自动 fallback，任一引擎失败都不影响翻译。

**真机端到端验证（一加 13T / Android 16）**：频道内真实英文消息被实时翻译成中文，例如
`do u have frame gen in f10 on? → 您的F10上是否开启了帧生成？`、
`What did you do about this → 您对此做了什么？`。超长请求若超时会回退原文，属预期行为。

隐私：交付版 `FLUXER_DIAG=0`，日志只输出 `TRANSLATED #N in=XB out=YB` 计数，
不打印任何消息正文；仅在自行调试时置 1 才会 dump 明文。

## 安装与激活

1. 手机已安装 **LSPosed (Zygisk) 1.9+** 与 Magisk/KernelSU。
2. 安装编译出的 `app-debug.apk`。
3. 打开 LSPosed → 模块 → 勾选「Fluxer 翻译注入」。
4. LSPosed → 作用域 → 勾选 **Fluxer (`com.fluxer`)**。
   （模块 manifest 里声明了 `xposedscope`，LSPosed 通常会自动预选。）
5. 打开模块的设置界面 → 点 **「开启无障碍服务」** → 在系统设置里打开
   **「Fluxer 点按翻译」**（点气泡翻译必需；仅用长按菜单入口可跳过此步）。
6. **强制停止** Fluxer 后重新启动（hook 在 `Application.attachBaseContext/onCreate` 阶段安装）。
7. 在设置界面配置目标语言并保存；再次重启 Fluxer。

## 配置

| 项 | 说明 |
|---|---|
| 目标语言 | 默认简体中文，支持繁中/英/日/韩/西/法/德/俄 |
| 翻译接口 | **B站 Index-Translate（默认·免费·免密钥·国内可达·无每日配额）**、MyMemory、Google、自定义 |
| 自定义接口 | 支持占位符 `{q}`（URL 编码后的原文）、`{sl}`、`{tl}`；返回纯文本或含 `translatedText`/`data`/`result` 的 JSON |
| 保留原文 | 译文后附带 `〔原文〕...` |
| 翻译自己的消息 | 默认关闭，避免把自己发的消息也翻译 |
| 最短翻译长度 | 默认 2，过滤表情/单字 |

## 验证是否生效

用 `logcat` 过滤：

```bash
adb logcat -s FluxerTrans FluxerA11y FluxerTransCfg
```

正常（点气泡模式）启动 Fluxer 后应看到：

```
FluxerTrans single-tap dispatcher installed
FluxerTrans single-message translate hook installed
FluxerA11y accessibility service connected
FluxerA11y tap receiver registered
```

轻点任意消息时，logcat 会出现：

```
FluxerTrans tap broadcast (750,566)
FluxerA11y tap hit len=45
```

并在 App 内弹出「翻译结果」对话框（原文在上、译文在下）。若看到
`no text node at (x,y)`，说明该坐标下没有可翻译的文本节点（点到了空白/按钮区），换个位置点消息正文。

若用长按菜单入口，会出现 `single-translate intercept host=translate.google.com len=42`。
若看到 `no resumed activity to host translation dialog`，
说明当时没有处于前台的 Activity，回到聊天界面再试一次即可。

## 已知限制

- **只翻译入站消息**：出站（自己发的）消息走 HTTPS REST，不经过 Gateway，不在本模块范围。
- **整帧翻译**：只处理在单个 `SSL_read` 数据块内完整到达的 WebSocket 帧。
  过大的消息若被拆成多个 TLS 记录则原样透传（避免破坏 Dart WebSocket 流）。
- **翻译是同步的**：翻译请求在 Dart 的 I/O 线程上发起，超时 1.2s/1.8s。
  有 LRU 缓存（400 条），重复内容不会重复请求；网络差时可能短暂卡顿。
- **版本兼容**：依赖 `libflutter.so` 导出 `SSL_read`/`SSL_write`/`SSL_read_ex`/`SSL_write_ex`。
  若某版 Fluxer 使用静态符号或改了 Gateway 压缩参数名，需要修改
  `native_lib.cpp` 里的 hook 列表与 `gateway.cpp` 里的查询串匹配。
- **设置读取**：`Config` 使用 `XSharedPreferences`。在部分 LSPosed 版本上，
  模块需以 `MODE_WORLD_READABLE` 写 prefs 才能被注入进程读到；若设置不生效，
  在 `SettingsActivity.save()` 中把 `MODE_PRIVATE` 改为 `MODE_WORLD_READABLE`。

## 法律与合规

仅供个人学习、研究和对自己账号内容的翻译使用。请勿用于侵犯他人隐私、
绕过付费功能或违反 Fluxer 服务条款的场景。翻译接口的使用需遵守其各自的条款。
