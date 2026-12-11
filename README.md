# DIY-your-voice-qq-WeChat

<p align="center">
  <a href="https://count.getloli.com/"><img src="https://count.getloli.com/@DIY-your-voice-qq-WeChat?theme=moebooru&padding=6&offset=2" alt="Moe Counter" /></a>
</p>

> An LSPosed module that lets you customize **voice messages** and **images** on WeChat / QQ.
> 微信 / QQ 语音与图片自定义发送模块（LSPosed），首个开源实现。

在微信 / QQ 聊天页挂一个悬浮球：搜索音乐或图片，点一下即可转成 SILK 语音发出去，
也可以直接发图片、选择音质下载、复制图片链接。所有 hook 点位、发送链路、搜索接口
都写在**可热导入的接口文件（JSON）**里，换宿主版本通常只改 JSON，不用重新编译模块。

**有问题请邮件联系：kuxia9007@gmail.com**

> ⚠️ **免责声明**：本项目仅供技术学习与研究。请遵守微信 / QQ 用户协议与当地法律法规，
> 不要用于骚扰、诈骗、伪造他人语音等用途。修改客户端行为存在账号风控风险，请自行评估。
> 使用本模块产生的一切后果由使用者本人承担。

---

## 目录

> 目录链接用固定锚点，本地预览与 GitHub 都能点开。

- [功能特性](#features)
- [界面一览](#ui)
- [安装与升级](#install)
- [快速上手](#quickstart)
- [工作原理（深入）](#principles)
  - [整体架构](#architecture)
  - [微信语音：三条发送链路](#wechat-voice)
  - [QQ 语音：NT kernel 直发](#qq-voice)
  - [图片发送：微信与 QQ 的差异](#image-send)
  - [dex 自动适配：为什么换版本不用重编](#dex-adapt)
  - [音频转码：MP3 → SILK](#silk)
- [接口文件](#interfaces)
- [脚本系统](#scripts)
  - [脚本能做什么](#script-capabilities)
  - [编写要求](#script-spec)
  - [`ctx` 能力清单](#ctx)
  - [样本展示](#samples)
  - [安装与调试](#script-install)
- [构建](#build)
- [项目结构](#structure)
- [常见问题](#faq)
- [安全与合规](#security)
- [第三方许可](#licenses)
- [联系](#contact)

<a id="features"></a>

## 功能特性

- **悬浮球 + 搜索面板**：纯系统控件实现（不引入 AndroidX），注入宿主进程，随开随用
- **双宿主、多发送通道**
  - 微信：`silk_inject`（默认，SILK 直插语音链）/ `native_task`（8080 早期通道）/ `record_replace`（录音替换兜底）
  - QQ：`silk_inject`（NT kernel 直发，QAuxiliary 同款）/ `record_replace`（兜底）
- **音乐搜索 → 试听 → 转码 → 发送** 全流程自动化，带实时进度；支持按音质选择下载（由脚本声明档位），下载按「歌曲-歌手」命名存到 `Download/VoiceHook/`，失败可逐级降档
- **图片搜索发送**：瀑布流懒加载一张张出图；支持多图源（由脚本扩展）、分组分类、预览、复制链接、发送不留相册副本（暂存于宿主私有目录，发后自动清理）
- **脚本系统**：把 `.js` 放进脚本目录即可扩展搜索源，支持 `home(ctx)` / `search(ctx)` / `resolve(item, ctx, quality)` / `qualities()`；自带音乐 / 图片 / 分组 / 弹窗示例模板，clone 下来即可运行
- **dex 自动适配**：语义锚点（混淆不改的日志字符串）+ 签名筛选自动定位 hook 点位，按包名 + 版本 + APK 大小指纹缓存，微信升级混淆表一般不用改模块
- **接口文件热导入**：读路径 / 粘贴 JSON 均可，导入即生效
- **隐藏桌面图标**：模块 App 内一键隐藏；拨号盘输入 `*#*#112233#*#*` 可重新打开

<a id="ui"></a>

## 界面一览

模块 App 首页：显示 LSPosed / Root 状态、三套主题色、宿主运行状态，以及脚本与接口入口。

<p align="center">
  <img src="image/app-home-theme.png" alt="模块 App 首页与主题色" width="320" />
  <img src="image/app-home-status.png" alt="脚本与运行状态" width="320" />
</p>

悬浮球面板：顶部胶囊区分当前类型（音乐红 / 图片蓝 / 脚本粉），四个页签为音乐 / 图片 / 脚本 / 接口。
音乐页搜索或直接刷榜单，行内有「下载 / 发送」；图片页支持「详细列表」和「瀑布流」两种布局，行内有「复制链接 / 发送」。

<p align="center">
  <img src="image/floating-music-list.png" alt="音乐榜单面板" width="320" />
  <img src="image/floating-image-list.png" alt="图片详细列表面板" width="320" />
  <img src="image/floating-image-grid.png" alt="图片瀑布流面板" width="320" />
</p>

脚本页：全部 / 音乐 / 图片分类，列出示例模板脚本，点「使用」即切换当前源；「怎么写」弹窗内嵌编写入门。

<p align="center">
  <img src="image/floating-script-list.png" alt="悬浮窗脚本页" width="320" />
  <img src="image/app-script-guide.png" alt="脚本编写帮助弹窗" width="320" />
</p>

脚本文件夹页：管理本地 `.js`（查看 / 安装到模块 / 删除），支持导出到下载目录、从下载目录同步回来、从网络链接导入。

<p align="center">
  <img src="image/app-script-folder.png" alt="脚本文件夹管理" width="320" />
  <img src="image/app-hide-icon-dialog.png" alt="隐藏桌面图标确认" width="320" />
</p>

<a id="install"></a>

## 安装与升级

### 环境要求

- Android 8.0+（minSdk 26）
- 已 root 并安装 [LSPosed](https://github.com/LSPosed/LSPosed)
- 微信 8.0.x / QQ NT 近期版本

### 步骤

1. 从 [Releases](https://github.com/kx9007/DIY-your-voice-qq-WeChat/releases) 下载最新 `VoiceHook-x.x.x.apk` 并安装；源码自行构建见[构建](#build)
2. LSPosed 管理器启用模块，勾选作用域：**微信**（QQ 可选）
3. **停止应用再重新打开**即可（不需要重启手机）：`am force-stop com.tencent.mm`，然后从桌面重新进入微信
4. 进入任意聊天窗口，屏幕上出现悬浮球
5. 首次发送前，在任意聊天里手动发一条普通消息，让模块捕获宿主的发送队列实例

> 排查第一步：打开模块 App 首页的「宿主运行状态」，看注入与适配状态。

<a id="script-push"></a>

### 脚本怎么装（重要）

脚本由模块 App 经 `ConfigProvider`（`content://com.kx.voicehook.config`）推入宿主私有目录
`files/voicehook/sources`。**外部 SD 卡目录在宿主 scoped storage 下读不到，不要直接 adb push 到 `/sdcard/`**。

```bash
# 1) 安装新模块后先启动一次模块 App，让 provider 上线
adb shell monkey -p com.kx.voicehook -c android.intent.category.LAUNCHER 1

# 2) 推送脚本（body_b64 为脚本内容的单行 base64）
adb shell content call --uri content://com.kx.voicehook.config \
  --method source_save --extra name:s:模板-音乐.js --extra body_b64:s:<BASE64>

# 3) 停止宿主再重开；日志出现「落盘脚本」即成功
adb shell am force-stop com.tencent.mm
```

模块 App 的「脚本」页也提供导入入口（本地文件 / 网络链接）。改脚本不需要重发 APK。

<a id="quickstart"></a>

## 快速上手

1. 聊天页点悬浮球 → 搜索面板
2. 输入歌名搜索（或直接刷榜单），点条目试听
3. 点「发送」→ 后台自动：下载 → 解码 → 转 SILK → 注入发送；弹窗关闭即完成
4. 图片：面板切到「图片」页 → 搜索 → 点条目进「瀑布流 / 详细列表」→「发送这张」
5. 下载音乐：音乐行点「下载」→ 弹窗选音质；某档失败会询问是否降一级
6. 换脚本 / 换配色：脚本页选脚本，模块 App 首页「主题色」改三套配色

<a id="principles"></a>

## 工作原理（深入）

<a id="architecture"></a>

### 整体架构

```
                        模块 App（com.kx.voicehook）
                  ConfigProvider ── 推脚本/接口 ──┐
                                                   │
  ┌──────────────────── 宿主进程（微信 / QQ）────────┼────────────────────┐
  │  LSPosed 注入 → HookMain → HostHooks（聊天页挂悬浮球）                 │
  │                                                                       │
  │  悬浮球面板 FloatingWindow                                             │
  │    ├─ 搜索：JsSource(Rhino) 执行 .js → {items, hasMore}                │
  │    ├─ 封面：ImageLoader（内存 LRU + 串行懒加载 + 预览快速池）           │
  │    └─ 点条目 → SendPipeline：下载 → 解码 → PCM → SILK                  │
  │                        │                                              │
  │          ┌──────────────┴───────────────┐                              │
  │          ▼                              ▼                              │
  │  微信：SilkInjectSender          QQ：QqSilkInjectSender                │
  │    SILK 直插语音链                 NT kernel sendMsg                   │
  │    (native_task / record_replace 兜底)  (record_replace 兜底)          │
  └────────────────────────────────────────────────────────────────────────┘
                                   │
                        接口文件 interfaces.default.json
                  hook 点位 / 发送链 / 会话识别 / 搜索源全部数据化
```

关键点：**模块不自己发消息，而是把数据塞进宿主自己的发送链**。消息头、上传、撤回、
多端同步全部由宿主完成，模块只负责「把音频变成宿主能收的格式，并调用它」。

<a id="wechat-voice"></a>

### 微信语音：三条发送链路

微信每个版本都换混淆表（8.0.80 里 `VoiceLogic` 实际叫 `w81.e1`，`startRecord` 叫 `h`，
`getAmrFullPath` 叫 `s`，`NetSceneUploadVoice` 叫 `w81.o`，`NetSceneQueue` 叫
`com.tencent.mm.modelbase.s1`），所以模块准备了三条链路，按 `apps.wechat.send.strategy` 选择，失败逐级回退：

**1. `silk_inject`（默认，静默直发）** —— 五步，全部由接口文件描述：

1. `startRecord(talker, prefix)` → 拿到 fileName
2. `getFullPath(fileName, create)` → 拿到微信语音目录绝对路径
3. 把转好的 SILK 文件拷到该路径
4. `new NetSceneUploadVoice(fileName, ...)` 构造上传场景
5. `NetSceneQueue.doScene(scene, 0)` 投递

发送队列实例通过 hook `doScene` / 构造器**自动捕获**；捕获不到时提示先手动发一条消息。
单条语音超过一定体积会被微信首传闸门拦下，模块按 SILK 帧切段，每段独立 fileName、独立气泡，
段间留缓冲避免连续投递被合并。微信对时长字段有硬校验（≤60000ms），更长的会被截断。

**2. `native_task`（微信 8.0.80 早期通道）** —— 类名来自实测开源模块 WxEntry：
服务定位器 → 文件/语音服务接口 → 语音上下文 → vfs 拷贝 SILK 到语音目录 → 构造发送任务 →
提交，由微信自己的管线执行 init / upload / send / update，全程无录音动画。类名在后期版本已失效，
对不上会自动回退。

**3. `record_replace`（万能兜底）** —— 参考 HookWxYYDemo：

- hook `android.media.AudioRecord#read`，把麦克风数据替换成我们准备好的 PCM
- 在聊天页定位「按住 说话」按钮，模拟 `ACTION_DOWN` → 等待音频时长 → `ACTION_UP`
- **宿主自己完成 SILK 编码和发送**，因此不存在格式/版本兼容问题

缺点是有录音动画、耗时等于音频时长；优点是几乎通吃所有版本。录音时还会从调用栈学到本版本
真实的语音链路类名（`VoiceChainDiscovery`），下次就能走更快的静默直发。

<a id="qq-voice"></a>

### QQ 语音：NT kernel 直发

QQ NT（9.3.25 / vc15220 实测）走的是 QAuxiliary 同款路线，**不依赖捕获即可构造会话**：

1. `QRoute.api(IRelationNTUinAndUidApi).getUidFromUin(uin)` → 拿到 uid
2. `new Contact(chatType=1, uid, "")` 凭空构造联系人
3. `createPttElement(filePath=我们的SILK)` 构建语音元素，kernel 自己读文件、算 md5、上传
4. `QRoute.api(IMsgService).sendMsg(contact, list, callbackProxy)` 直发并等回调

兜底链：`getUidFromUin` 返回空 → 复用 hook `sendMsg` 捕获到的 `Contact`（持久化，QQ 重启后无需
重新手发消息）→ 再不行用 NapCat 手工构造 Contact。模块自己调用时打标记，避免把自己构造的
Contact 当成真值缓存下来。

两个版本差异靠**真值捕获**解决，不靠猜：`PttElement.setDuration(int)` 的时长单位（秒还是毫秒）
由 hook 记录宿主自己写入的值来定案；SILK 码率把 QQ 的 `bitRate` 拉到 100000（实测只有 24000
下限校验、无上限），并关闭 DTX 减少静音段的失真。

<a id="image-send"></a>

### 图片发送：微信与 QQ 的差异

**QQ** —— NT kernel 直发（NapCat 配方），与语音共用 `sendMsg` 链：
`PicElement` / `FileElement` 直接给 `sourcePath` / `filePath` 本地路径，kernel 自己读文件、
算 md5、上传。

**微信** —— 主路线是 `SendImgProxyUI` 入口直调。这是微信自己的「外部分享图片到会话」透明
代理 Activity（`com.tencent.mm.ui.chatting.SendImgProxyUI`，老版本在 `com.tencent.mm.ui.tools`），
`onCreate` 读 Intent 后走 `ImgSendLogic`，构造 `MsgInfo(type=3)` + `ImgUpload` 并入队，全部由微信完成：

```java
Intent it = new Intent();
it.setClassName("com.tencent.mm", "com.tencent.mm.ui.chatting.SendImgProxyUI");
it.putExtra("GalleryUI_ToUser", talker);                        // 目标会话
it.putExtra("CropImage_OutputPath_List", new ArrayList<>(path)); // 图片绝对路径
```

extras 名单来自反汇编实证。发图前把图片暂存到**微信自己的私有目录**
`Android/data/com.tencent.mm/files/VoiceHook/` —— 微信进程可读，但 MediaStore 不索引，
所以**图片不会出现在系统相册**；提交后延时清理，每次发图顺手删掉 1 小时以上的残留。
入口类找不到时回退到「捕获重放」（克隆用户手动发图时的队列场景），再不行才保存到相册并提示。

<a id="dex-adapt"></a>

### dex 自动适配：为什么换版本不用重编

`DexResolver` 的思路是：**微信混淆类名、方法名，但日志 TAG 这类字符串常量不会混淆**。
`VoiceLogic` 里必然有 `"MicroMsg.VoiceLogic"`，找到引用它的类就找到了 VoiceLogic，方法再按
签名筛选。一个字符串常命中多个类（队列、桶、调试命令都可能引用 `MicroMsg.NetSceneQueue`），
所以先返回全部候选，再用 final 修饰、继承关系、方法签名二次筛选。

适配规则本身也是数据化的（`DexRule`，读接口文件的 `apps.wechat.adapt.roles`），新版本只需改
JSON 热生效。结果按「包名 + 版本 + versionCode + APK 大小 + 配置版本」做指纹缓存，命中即零开销；
指纹变化自动作废重扫；面板上点适配状态行可强制重扫。

<a id="silk"></a>

### 音频转码：MP3 → SILK

下载 → `MediaCodec` 解码为 PCM → `SilkCodec`（JNI 调 `libsilk_codec.so`，预编译包已带）编码为 SILK
→ 交给上述任一发送通道。诊断产物可导出到 `Download/VoiceHook/`，用 `tools/silk-info.py` 离线校验
码率 / 帧数 / DTX。

<a id="interfaces"></a>

## 接口文件

核心思想：**hook 点位、发送链路、搜索 API 全部数据化**。内置默认接口文件在
`app/src/main/assets/interfaces.default.json`，用户可在模块 App 导入自定义版本覆盖。

- 导入位置：模块 App「接口」页（读 `/sdcard/VoiceHook/interfaces.json` 或粘贴 JSON）
- 模板：[`example/voicehook.interfaces.example.json`](example/voicehook.interfaces.example.json)
- 字段级参考：`app/src/main/assets/interfaces.default.json` 内嵌的 `_fields_reference`

结构速览：

```jsonc
{
  "_revision": 63,                  // 版本闸门：低于内置基准的旧缓存会被丢弃
  "apps": {
    "wechat": {
      "packages": ["com.tencent.mm"],
      "chatActivities": ["*ChattingUI*", "..."],
      "talker":   { "...": "从 Activity / Intent / 字段识别对方 id" },
      "send":     { "strategy": "silk_inject", "steps": { "...": "发送链点位" } },
      "adapt":    { "enabled": true, "roles": { "...": "dex 语义锚点 + 签名规则" } },
      "silk":     { "bitRate": 100000, "useDtx": false },
      "voiceButton": { "...": "录音按钮特征" }
    },
    "qq": { "...": "同构，含 NT kernel 直发参数" }
  },
  "search": { "music": { "...": "搜索源配置" }, "image": { "...": "搜索源配置" } }
}
```

<a id="scripts"></a>

## 脚本系统

<a id="script-capabilities"></a>

### 脚本能做什么

一个脚本 = 一个 `.js` 文件，放进模块后悬浮窗对应页就会出现。脚本是**纯 JavaScript**
（Rhino 引擎，ES5 语法），拿不到任何 Java 类，能力全部从 `ctx` 走：

- 联网拿数据（GET / POST / JSON / 表单 / 超时 / 自定义请求头）
- 产出列表条目（封面、播放/图片地址、时长、请求头）
- 弹提示框（支持 Markdown 与彩色文字）、持久化键值
- 声明音质档位，按用户选择二次解析真实地址

**不能**读聊天记录、拿账号数据、反射 Java —— 这是有意的能力边界。

<a id="script-spec"></a>

### 编写要求

**1. 头部注释（必填）**：导入前模块要先展示「这是什么」，这一步不执行脚本，元信息必须是文件开头
前 60 行的纯文本注释：

```js
/* ============================================================
 * 脚本名称：我的音乐
 * 脚本作者：me
 * 脚本版本：1.0.0
 * 适用类型：music          // music 或 image
 * 搜索方法：GET https://api.example.com/search?key=...
 * 图标：https://example.com/icon.png   // 也支持 emoji / base64
 * 脚本说明：一句话说清能搜什么
 * ============================================================ */
```

| 键 | 必填 | 说明 |
| --- | --- | --- |
| 脚本名称 / `name` | ✅ | 列表和悬浮窗顶部显示的名字 |
| 适用类型 / `kind` | ✅ | `music`（音乐）或 `image`（图片），也认中文 |
| 脚本作者 / `author` | | 列表元信息行 |
| 脚本版本 / `version` | | 同上 |
| 脚本说明 / `desc` | | 两行说明，也在安装确认弹窗出现 |
| 搜索方法 / `search` | | 纯展示，方便别人看懂 |
| 图标 / `icon` | | 网络图 / base64 / emoji 三种写法；缺省显示「音」「图」 |

**2. 入口函数**（都可选，至少一个能产出条目）：

| 函数 | 何时调用 | 返回 |
| --- | --- | --- |
| `home(ctx)` | 切到该类型页且搜索框为空 | `{ items, hasMore }` 或数组 |
| `search(ctx)` | 用户输入关键词 | 同上 |
| `qualities()` | 用户点「下载」时读档位表 | `[["值","显示名"], ...]` 或 `[{value,label}]`，从高到低 |
| `resolve(item, ctx, quality)` | 点条目时现算真实地址（可带音质档位） | 字符串或 `{ url, headers }` |

**3. 条目字段**：`id`（唯一）/ `title` / `subtitle` / `cover` / `media` / `duration`（毫秒）/
`headers` / `extra` / `action:"search"` + `keyword`（把这一条变成搜索词而非歌）。
`media` 和 `cover` 都为空的条目会被丢弃。

**4. 分页**：返回 `{ items, hasMore }` 由 `hasMore` 决定；返回纯数组时，本页装满
（≥ `ctx.limit`，默认 20）就认为有下一页。用户滑到底会用 `ctx.page + 1` 再调一次。
接口若是 0 基分页记得 `ctx.page - 1`。

**5. 语法限制**：ES5 only（用 `var`、`function`，不要用 `let` / `const` / 箭头函数 / `import`）；
不能 `new` Java 类；脚本在受限 Rhino 上下文里跑，网络白名单之外拿不到任何东西。

<a id="ctx"></a>

### `ctx` 能力清单

| 分类 | 方法 |
| --- | --- |
| 请求 | `ctx.get(url[, headers])`、`ctx.post(url, body[, headers])`、`ctx.getJson`、`ctx.postJson`、`ctx.request(url, {method, headers, body, form, json, timeoutMs, cookies})` |
| 请求返回 | `request` 返回 `{ ok, status, body, text, type, headers, cookies, json() }`；`get`/`post` 直接返回响应体字符串 |
| 编解码 | `ctx.encode` / `ctx.decode`（URL）、`ctx.b64` / `ctx.b64d`、`ctx.hex` / `ctx.unhex` |
| 哈希 | `ctx.md5`、`ctx.sha1`、`ctx.sha256`、`ctx.hmacSha1(key, data)`、`ctx.hmacSha256(key, data)` |
| JSON | `ctx.parse(text)`、`ctx.stringify(obj)` |
| 正则 | `ctx.match(text, re)`、`ctx.matchAll(text, re)`、`ctx.replace(text, re, to)` |
| 时间 | `ctx.now()`（毫秒）、`ctx.time(format)` |
| 杂项 | `ctx.random()`、`ctx.uuid()`、`ctx.sleep(ms)`（≤10 秒） |
| 日志 | `ctx.log(...)` / `console.log(...)` → `adb logcat -s VoiceHook` |
| 弹窗 | `ctx.alert` / `ctx.confirm` / `ctx.prompt` / `ctx.toast`（全局同名函数也能直接用） |
| 存储 | `ctx.store.get(key, def)` / `ctx.store.set(key, value)` |

上下文变量：`ctx.keyword`（首页为空）、`ctx.home`、`ctx.page`（从 1 起）、`ctx.limit`、
`ctx.kind`（`music` / `image`）、`ctx.sourceId`、`ctx.scriptName`。

弹窗正文支持 Markdown：标题、粗斜体、删除线、行内/多行代码、列表、引用、表格、分割线，
以及 `<color=#ff3b30>红</color>` / `<font color="...">` 彩色文字。

<a id="samples"></a>

### 样本展示

**榜单 + 一步式播放**（`samples/模板-音乐.js` 核心骨架）：

```js
var TOP_API = "https://api.example.com/top";
var SEARCH_API = "https://api.example.com/search";

function playUrl(mid) {
  return "https://api.example.com/play?mid=" + encodeURIComponent(mid) + "&redirect=1";
}

function toItem(s) {
  return {
    id: s.songId,
    title: s.name,
    subtitle: "No." + s.rank + " · " + s.singerName,
    cover: s.cover,
    media: playUrl(s.mid),          // 会 302 到音频的接口地址，点一次换一次新地址
    duration: s.interval * 1000
  };
}

function home(ctx) {
  var j = ctx.parse(ctx.get(TOP_API + "?top_id=4&page=" + ctx.page + "&limit=" + ctx.limit));
  var list = j.data.list || [], out = [];
  for (var i = 0; i < list.length; i++) out.push(toItem(list[i]));
  return { items: out, hasMore: list.length >= ctx.limit };
}

function search(ctx) {
  var url = SEARCH_API + "?keyword=" + encodeURIComponent(ctx.keyword)
          + "&page=" + ctx.page + "&limit=" + ctx.limit;
  var j = ctx.parse(ctx.get(url));
  var list = j.data.songs || [], out = [];
  for (var i = 0; i < list.length; i++) out.push(toItem(list[i]));
  return { items: out, hasMore: list.length >= ctx.limit };
}

// 音质选择：宿主点「下载」时弹这个列表，选中值作为第三参传给 resolve
function qualities() {
  return [
    { value: "flac",     label: "无损 FLAC" },
    { value: "exhigh",   label: "320k" },
    { value: "standard", label: "128k" }
  ];
}

function resolve(item, ctx, quality) {
  var q = quality || "standard";
  return { url: "https://api.example.com/play?mid=" + item.id + "&type=" + q,
           headers: { "User-Agent": "Mozilla/5.0" } };
}
```

**点击才解析地址 + 图片瀑布流**（`samples/模板-音乐.js` / `samples/模板-图片.js` 骨架）：

```js
// 音乐：media 先空着，点了再算
function search(ctx) {
  var j = ctx.parse(ctx.get("https://api.example.com/search?kw="
      + encodeURIComponent(ctx.keyword) + "&offset=" + (ctx.page - 1) * ctx.limit));
  var songs = j.result.songs || [], out = [];
  for (var i = 0; i < songs.length; i++) {
    out.push({ id: songs[i].id, title: songs[i].name,
               subtitle: songs[i].artists[0].name,
               cover: songs[i].album.picUrl, media: "" });
  }
  return { items: out, hasMore: songs.length >= ctx.limit };
}
function resolve(item, ctx) {
  var j = ctx.parse(ctx.get("https://api.example.com/url?id=" + item.id));
  return { url: j.data[0].url, headers: { Referer: "https://music.example.com/" } };
}
```

```js
// 图片：封面用缩略图，media 用原图；路径风格反代绕开防盗链
function home(ctx) {
  var j = ctx.parse(ctx.get("https://api.example.com/gallery?page=" + ctx.page));
  var out = [];
  for (var i = 0; i < j.data.length; i++) {
    var it = j.data[i];
    out.push({ id: String(it.pid), title: it.title, subtitle: "画师：" + it.author,
               cover: IMG_PROXY + it.thumbPath, media: IMG_PROXY + it.originPath });
  }
  return { items: out, hasMore: true };
}
```

完整可运行模板见 `samples/`：`模板-通用骨架.js`（从零起步）、`模板-音乐.js`（音质解析）、
`模板-图片.js`（分组 / 排序 / 瀑布流与列表双布局）、`示例-弹窗.js`（alert / confirm / prompt）。
这些模板只用公开无需 key 的图源，导入即可看到效果；带私人接口的脚本不随仓库分发。

<a id="script-install"></a>

### 安装与调试

模块 App →「脚本」→ 导入（本地文件 / 网络链接），或按[上面的 adb 通道](#script-push)推送。
改完脚本回悬浮窗「脚本」页点「刷新 / 切换脚本」即可，不用重发 APK。

```bash
adb logcat -s VoiceHook
```

| 日志 | 含义 |
| --- | --- |
| `脚本搜索完成 xxx：第 1 页 20 条（还有更多）` | 拿到多少、有无下一页 |
| `脚本执行失败 …` | 异常信息，含行号 |
| `落盘脚本： xxx.js` | provider 推送成功，宿主已接收到新脚本 |

常见坑：列表空 → 字段名不对或 `media`/`cover` 都为空；点了没反应 → `resolve` 返回空或缺 Referer；
弹窗不出 → 别在 `setTimeout` 里调；改完没生效 → 忘了「从下载目录同步回来」或模块 App 没启动导致
provider 没上线。完整排错见 [`docs/脚本开发指南.md`](docs/脚本开发指南.md)。

<a id="build"></a>

## 构建

### 直接下载

不折腾编译的话，从 [Releases](https://github.com/kx9007/DIY-your-voice-qq-WeChat/releases) 下载 APK 即可。

### 手工构建（推荐，无 Gradle 也能编）

需要 JDK 17 + Android SDK（build-tools 35.0.0、platform android-34）：

```bash
export ANDROID_SDK_ROOT=/path/to/Android/Sdk   # Windows 填本机实际路径，也可用 ANDROID_HOME
./build-apk.sh        # aapt2 → javac → d8 → zipalign → apksigner
```

签名密钥默认在 `.libs/` 下自动生成（仅供开发调试）；正式分发请用自有密钥：

```bash
KS_FILE=/path/to/my.jks KS_PASS=... KS_ALIAS=... ./build-apk.sh
```

产物：`VoiceHook-<版本>.apk`。

### Android Studio / Gradle

仓库没有 gradlew wrapper，用 Android Studio 打开或本地 Gradle 执行 `assembleRelease`。
需要本地 SILK 编码时先编 native 库：

```bash
NDK=/path/to/android-ndk bash build-native.sh   # 或先设 ANDROID_SDK_ROOT
```

预编译的 `libsilk_codec.so` 已放在 `app/src/main/jniLibs/`，一般无需重编。

<a id="structure"></a>

## 项目结构

```
app/src/main/java/com/kx/voicehook/
├── HookMain.java          # LSPosed 入口
├── Constants.java         # 版本与配置版本闸门
├── hook/                  # HostHooks（悬浮球挂载）/ TalkerResolver（会话识别）
├── core/                  # HostEnv / ConfigStore / ChatSession / AppConfig
├── ui/                    # FloatingWindow（搜索面板 / 试听 / 进度 / 图片预览）
├── net/                   # Fetcher / Http / ImageLoader / MediaResolver
├── audio/                 # SilkConverter / PcmUtil / SilkCodec
├── send/                  # 发送通道：SilkInjectSender / QqSilkInjectSender /
│                          # NativeTaskSender / RecordReplaceSender /
│                          # WechatImageSender / DexResolver / AdaptManager
├── source/                # JsSource（Rhino 脚本引擎）/ SourceStore
└── app/                   # 模块自身 UI / ConfigProvider / DialCodeReceiver
app/src/main/assets/       # 内置接口文件 + xposed_init
app/src/main/cpp/          # SILK JNI 源码
image/                     # 本文档使用的界面截图
samples/                   # 可运行脚本模板（通用 / 音乐 / 图片 / 弹窗）
example/                   # 接口文件模板
docs/                      # 脚本开发指南 + 第三方许可文本
tools/                     # SILK / 音频诊断工具
```

<a id="faq"></a>

## 常见问题

**悬浮球不出现？**
确认 LSPosed 已勾选宿主作用域并重启过宿主；用面板的「页面名」调试开关确认当前 Activity
是否命中 `chatActivities`。支付 / 钱包 / 内置浏览器 / 邮件 / 小程序等沉浸式页面会主动不挂球，
避免 insets 二次分配导致内容偏移与黑块。

**装了新版本但行为没变？**
**停止应用（微信 / QQ）再重新打开即可，不需要重启手机**。另外确认模块 App 曾启动过一次，
否则 `ConfigProvider` 未上线，宿主拉不到更新后的脚本。接口文件有 `_revision` 闸门，旧缓存会自动丢弃。

**第一次发送失败 / 提示「队列实例未捕获」？**
`record_replace` 不受影响；`silk_inject` 需先捕获宿主发送队列：在任意聊天手动发一条普通消息即可。

**音乐没封面 / 播放的是别的歌？**
部分接口对某些歌返回无效的 `mid` / `albumMid`。脚本只保留能解析出真实 mid 的条目，
无效封面显示 ♪ 占位图；这样列表里剩下的歌都能正确播放。

**图片列表看不到、点开却秒开？**
瀑布流封面走单线程串行队列并去重、页面重渲染时作废旧任务；预览走独立快速池。
如果仍不显示，先看模块日志里「图片加载失败」的地址。

**发图后相册里多了图片？**
1.0.118 起暂存到微信私有目录，MediaStore 不索引，不会进相册，发送后自动清理。
若发现残留，检查日志里是否提示退回公共目录兜底。

**单条语音为什么最长 60 秒？**
微信对语音时长字段有硬校验（≤60000ms），更长的会截断；QQ 无此限制。

<a id="security"></a>

## 安全与合规

- 接口文件可能含你自己的 API Key；`ConfigProvider` 是导出的只读桥，同机其他 App 理论上可读，
  **不要在共用设备上保存敏感凭据**
- 模块读写 `Download/VoiceHook/` 仅用于诊断导出（SILK / XML 产物），可随时删除
- 请勿用于伪造他人语音、骚扰、诈骗等场景——那是使用者的责任，与本项目无关
- `image/` 内的界面截图由使用者自行提供，仅用于展示界面结构

<a id="licenses"></a>

## 第三方许可

见 [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) 与 `docs/third_party/`。
本项目自身代码使用 MIT License（见 [`LICENSE`](LICENSE)）。

<a id="contact"></a>

## 联系

问题、建议、PR 欢迎邮件联系 **kuxia9007@gmail.com**。
PR 请先开 issue 或直接邮件沟通方向。
