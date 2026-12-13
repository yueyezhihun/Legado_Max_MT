# 在线朗读引擎预设（T9）

本文件说明 `app/src/main/assets/defaultData/httpTTS.json` 里新增的 6 条内置朗读引擎预设：参数从哪来、用户要填什么、已知限制，以及「老用户升级后怎么拿到新预设」。

> 适用范围：T9 交付时的 mtsk（iOS 原版）→ Legado 直译结果。参数以 `mtsk/mtsk/Core/Speech/Providers/*.swift` 为准；Legado 侧行为以 `app/src/main/java/io/legado/app/` 下代码为准。代码永远比文档准确。
>
> 状态：**未做真机联调**（本环境无网络、无 Android 运行环境）。每条的 Key 都只留占位，需用户自己填；文末「未能从源码确认的参数」列出所有需要实测核对的点。

## 一、总览

6 条预设按 `name` 排序插在「1.百度 / 2.阿里云语音」之后、`🌈Next引擎` 之前。`id` 全部为负数（`-101`～`-106`），因为 `HttpTTSDao.deleteDefault()` 只删 `id < 0`（`data/dao/HttpTTSDao.kt:40-41`），负数 id 才是「内置默认项」的身份标识。

| name（列表显示） | id | 端点 | 鉴权 | 响应解密 | JSON 路径 | contentType |
|---|---|---|---|---|---|---|
| 3.豆包·火山引擎 | -101 | `https://openspeech.bytedance.com/api/v1/tts` | `Authorization: Bearer;<token>`（分号，注意） | `base64` | `$.data` | `audio/mpeg` |
| 4.MiniMax 语音 | -102 | `https://api.minimax.chat/v1/t2a_v2` | `Authorization: Bearer <key>` | `hex`（优先）| `$.data.audio` | `audio/mpeg` |
| 5.小米 MiMo | -103 | `https://api.xiaomimimo.com/v1/chat/completions` | `Authorization: Bearer <key>` **且** `api-key: <key>` | `base64` | `$.choices[0].message.audio.data` | `audio/mpeg` |
| 6.讯飞在线语音 | -104 | `https://api.xfyun.cn/v1/service/v1/tts` | `X-Appid / X-CurTime / X-Param / X-CheckSum`（MD5 签名，jsLib 现算） | `none`（裸字节） | — | `audio/mpeg` |
| 7.OpenAI 兼容 TTS | -105 | `{BaseUrl}/audio/speech` | `Authorization: Bearer <key>` | `none`（裸字节） | — | `audio/mpeg` |
| 8.Fish Audio | -106 | `https://api.fish.audio/v1/tts` | `Authorization: Bearer <key>` | `none`（裸字节） | — | `audio/mpeg` |

6 条公共项：

- `concurrentRate: "0"`（不额外限速；真被 429 时改成 `"1500"` 之类即可）
- `enabledCookieJar: false`
- `loginUrl` 为空的 `function login() {}` 占位，避免设置页点「登录」时报 `Function login not implements`
- `loginUi` 里的 `default` 值会在用户第一次打开设置页时被 `getLoginInfoMap()` 自动写成初始值（`data/entities/BaseSource.kt:190-218`），所以用户只需要改 Key，其余留空即为源码默认值
- **不含任何真实 Key**，全部占位

### 依赖 T8（JSON 音频解码钩子）

`audioDecode` / `audioJsonPath` 两个字段由并行任务 T8 加到实体上（`HttpTTS.kt`）。在 T8 落地前，这两个字段在 JSON 里是无效字段，解析不受影响（`HttpTTS.fromJsonDoc` 只读已知字段）。

另一条硬依赖是**处理顺序**：`getSpeakStream()` 现在把 `Content-Type: application/json` 一律当错误抛（`service/HttpReadAloudService.kt:368-372`）。T8 必须在这次「JSON 即错误」判断**之前**用 `audioJsonPath` 取值并解码，否则豆包/MiniMax/MiMo 三条（响应体就是 JSON）会在解码前被抛错。讯飞/OpenAI/Fish 是裸字节，不受影响。

`contentType` 在 Legado 里是**正则**，用来核对响应头（`HttpReadAloudService.kt:373-379`）。6 条统一写 `audio/mpeg`，因为 6 家默认输出都是 mp3（豆包 `encoding:"mp3"`、MiniMax `format:"mp3"`、MiMo `format:"mp3"`、讯飞 `aue:"lame"`、OpenAI `response_format:"mp3"`、Fish `format:"mp3"`）。

## 二、用户需要填什么

| 预设 | 必填 | 选填（已有默认值） |
|---|---|---|
| 豆包 | `AppId`、`AccessToken` | `Cluster`（默认 `volcano_tts`）、`Voice`（默认 `zh_female_shuangkuai`） |
| MiniMax | `ApiKey` | `Model`（`speech-01-turbo`）、`Voice`（`male-qn-qingse`） |
| 小米 MiMo | `ApiKey` | `Model`（`mimo-v2.5-tts`）、`Voice`（`冰糖`）、`Instruction`（`请朗读以下内容`） |
| 讯飞在线 | `AppId`、`ApiKey` | `Voice`（`xiaoyan`） |
| OpenAI 兼容 | `BaseUrl`、`ApiKey` | `Model`（`tts-1`）、`Voice`（`alloy`） |
| Fish Audio | `ApiKey` | —（要指定音色见下文第 3.6 节） |

## 三、逐条参数来源

下面每条的「Swift 行号」指 `mtsk/mtsk/Core/Speech/Providers/<文件>.swift`。

### 3.1 豆包（火山引擎）

| Legado 字段 | 值 | 来源 |
|---|---|---|
| url 端点 | `https://openspeech.bytedance.com/api/v1/tts` | `DoubaoTTSProvider.swift:22` |
| `Authorization` | `Bearer;<AccessToken>` | `:92`（**分号不是空格**，火山引擎特有写法） |
| `Content-Type` | `application/json` | `:93` |
| body `app{appid,token,cluster}` | 登录三项 | `:101-105` |
| body `user{uid}` | `legado` | `:106-108`（源码固定 `mtsk_user`） |
| body `audio.voice_type` | 默认 `zh_female_shuangkuai` | `:98`（`:97` 空值回退） |
| body `audio.encoding` | `mp3` | `:111`（wav 请求才发 wav） |
| body `audio.speed_ratio` | `min(max(speakSpeed/10, 0.5), 2.0)` | `:112` 的 clamp 上下限 |
| body `audio.volume_ratio` / `pitch_ratio` | `1.0` / `1.0` | `:113-114` |
| body `request{reqid,text,text_type,operation}` | `java.randomUUID()` / 朗读文本 / `plain` / `query` | `:116-121` |
| 响应解析 | `code` 必须为 `3000`（或 0），音频在 `data`，**base64** | `:177-187` |

已知限制：单次文本上限 1024 字（`:48` `maxInputLength`），长段要分段朗读。

### 3.2 MiniMax

| Legado 字段 | 值 | 来源 |
|---|---|---|
| url 端点 | `https://api.minimax.chat/v1/t2a_v2` | `MiniMaxTTSProvider.swift:22` |
| `Authorization` | `Bearer <ApiKey>` | `:86` |
| body `model` | 默认 `speech-01-turbo` | `:23` |
| body `text` / `stream` | 朗读文本 / `false` | `:107-108` |
| body `voice_setting{voice_id,speed,vol,pitch}` | 默认 `male-qn-qingse`；speed `min(max(...,0.5),2.0)`；`vol:1.0`；`pitch:0` | `:92-99` |
| body `audio_setting{sample_rate,bitrate,format,channel}` | `32000 / 128000 / mp3 / 1` | `:110-115` |
| 响应解析 | `data.audio` 是 **hex** 字符串（解码失败再试 base64） | `:179-192` |

已知限制 / 待确认：

- **`GroupId` 没有加**。backlog `analysis/07-delta-porting-backlog.md` §7.3.4 写的是「`GroupId` query」，但 `MiniMaxTTSProvider.swift` 全文没有 `group_id` / `GroupId`（grep 无命中），端点也不带 query，所以按源码直译 = 不加。若用户的账号/接口版本要求 GroupId，在 url 尾部自己加 `?GroupId=xxx`。
- 单次上限 4000 字（`:48`）。hex 体积是二进制的 2 倍，长文本响应会比较大。

### 3.3 小米 MiMo

| Legado 字段 | 值 | 来源 |
|---|---|---|
| url 端点 | `https://api.xiaomimimo.com/v1/chat/completions` | `MiMoTTSProvider.swift:34` |
| 请求头 | `Authorization: Bearer <key>` **和** `api-key: <key>` 两个都要 | `:174-175` |
| body `model` | 默认 `mimo-v2.5-tts` | `:35` |
| body `messages` | `[{role:user, content:指导语}, {role:assistant, content:朗读文本}]` | `:293-306` |
| 指导语默认值 | `请朗读以下内容` | `:36` `defaultUserInstruction` |
| body `audio{voice,format,speed}` | 音色默认 `冰糖`；`mp3`；speed `min(max(...,0.5),2.0)` | `:264-274`、`:61-74`（音色归一化：`bingtang`/`冰糖`/空 → `冰糖`） |
| 响应解析 | `choices[0].message.audio.data`，**base64** | `:340-353` |

已知限制：MiMo V2.5 会把朗读文本里的 `（）`、`()`、`[]` 当成行内音频/风格标签（`:210-255` 的 `sanitizedSpokenText`）。iOS 版可以按开关清洗；Legado 预设不做清洗，正文里出现这类括号会被当成标签处理。402 表示余额/额度用尽（`:199-201`）。

### 3.4 讯飞在线语音

| Legado 字段 | 值 | 来源 |
|---|---|---|
| url 端点 | `https://api.xfyun.cn/v1/service/v1/tts` | `XunfeiTTSProvider.swift:38` |
| `X-Appid` | 登录信息 `AppId` | `:134` |
| `X-CurTime` | 秒级时间戳 | `:108`、`:135` |
| `X-Param` | 参数字典的 JSON 再 base64（NO_WRAP） | `:114-125`、`:136` |
| `X-CheckSum` | `MD5(apiKey + curTime + paramBase64)`，小写 hex | `:127-130`、`:137` |
| body | `text=<urlencode(朗读文本)>`（form 表单） | `:141-143`、`:138` Content-Type |
| 参数字典 | `auf:"audio/L16;rate=16000"`、`aue:"lame"`(mp3)、`voice_name`、`speed`、`volume:"50"`、`pitch:"50"`、`engine_type:"intp65"` | `:114-122` |
| 语速 | iOS：`Int(min(max(speed*50,1),100))`（0～100 档） | `:112` |
| 音色默认 | `xiaoyan` | `:110` |
| 响应 | **优先裸音频字节**（Content-Type 含 audio 或以 `ID3`/帧头开头） | `:151-156` |

实现方式与其他 5 条不同：`url` 写成 `@js:seTtsXunfeiRequest(speakText, speakSpeed);`，签名/时间戳都在 jsLib 里现算。

**为什么不放在 `header` 字段的 `@js` 里**：`BaseSource.getHeaderMap()` 的 `@js` 作用域只注入 `java/source/baseUrl/cookie/cache`（`data/entities/BaseSource.kt:107-136`、`:359-389`），**没有 `speakSpeed`**，签名里的 `speed` 档位就拿不到；而 `AnalyzeUrl` 的 `@js`（`model/analyzeRule/AnalyzeUrl.kt:375-399`）注入了 `speakText`/`speakSpeed`，所以整条请求串在一次 JS 里生成最合适——顺带保证 `X-CurTime` 与参与签名的 `curTime` 是同一次取值，不会跨秒错位。

jsLib 里用 `Packages.java.security.MessageDigest` 和 `Packages.android.util.Base64`，与现有「2.阿里云语音」条目的 `loginUrl` 写法同源（同一条目里也用 `Packages.javax.crypto.Mac` / `Packages.android.util.Base64`），不新增任何 Kotlin 代码。

已知限制 / 待确认：

- `audioDecode` 取 `none`（按 Swift 的**主路径**裸字节）。Swift 另外兜底了「返回 JSON 且 `code` 为 `0`/`000000`、音频在 `data` 且为 base64」的分支（`:159-181`）。如果你的讯飞接口返回的是 JSON，把这条的 `audioDecode` 改成 `base64`、`audioJsonPath` 改成 `$.data` 即可。
- 只需 `AppId` + `ApiKey`。`apiSecret` 是 WebSocket 版鉴权用的（`:94-102` 才读它），REST 版用不到，所以没放进 `loginUi`。
- 语速映射：`speakSpeed * 5` 并夹到 1～100（`speakSpeed` 正常速度是 10，见下表）。
- 单次上限 1000 字（`:65`）。

### 3.5 OpenAI 兼容 TTS

| Legado 字段 | 值 | 来源 |
|---|---|---|
| url | `{BaseUrl}/audio/speech` | `OpenAICompatibleTTSProvider.swift:66-79`（`resolveEndpointURL`） |
| 默认 BaseUrl | `https://api.openai.com/v1` | `:25` |
| `Authorization` | `Bearer <ApiKey>` | `:98` |
| body `model` / `input` / `voice` | `tts-1` / 朗读文本 / `alloy` | `:102-108` |
| body `response_format` / `speed` | `mp3` / `min(max(...,0.25),4.0)` | `:109-110` |
| 响应 | 裸音频字节 | `:122-126` |

已知限制：Swift 的 `resolveEndpointURL` 会自动补 `/v1`（base 以 `/v1` 结尾就直接拼 `/audio/speech`，否则拼 `/v1/audio/speech`）。JSON 模板做不了这种条件判断，**预设按「`BaseUrl` 里要含版本段」处理**：默认值 `https://api.openai.com/v1` 可以开箱用；填第三方中转时请填到版本段为止（如 `https://xx.com/v1`）。单次上限 4096 字（`:45`）。

### 3.6 Fish Audio

| Legado 字段 | 值 | 来源 |
|---|---|---|
| url 端点 | `https://api.fish.audio/v1/tts` | `FishTTSProvider.swift:25` |
| `Authorization` | `Bearer <ApiKey>` | `:83` |
| body `text` / `format` / `normalize` | 朗读文本 / `mp3` / `true` | `:87-91` |
| body `prosody.speed` | `min(max(speakSpeed/10, 0.5), 2.0)` | `:97-99`（源码仅在 `speed != 1.0` 时带；预设恒带 1.0 也无害） |
| body `reference_id` | **省略** | `:93-95`（源码仅在 voice 非空时才带；为空就不带，用服务端默认音色） |

已知限制：预设默认**不指定音色**，所以只需要填 API Key 就能试听。要指定音色时，编辑该条目、在 body 里加一项 `"reference_id": "你的音色ID"`（音色 ID 来自 Fish 的音色页，**不是**中文名）。Swift 里 `defaultModel` 是 `s2.1-pro-free`（`:26`），但 Fish 的 `/v1/tts` body 里没有 model 字段，所以预设也没写 model。单次上限 1000 字（`:45`）。

### 3.7 语速/文本占位符是怎么映射的

Legado 的 HTTP 朗读把 `speakSpeed` 传给 `AnalyzeUrl`，值是 `AppConfig.speechRatePlay + 5`（`service/HttpReadAloudService.kt:94`、`:537`），而 `AppConfig.defaultSpeechRate = 5`（`help/config/AppConfig.kt:646`），所以**正常速度 = `speakSpeed` 10**。用户刻度 `ttsSpeechRate` 取值 0～45（`ui/book/read/config/ReadAloudActivity.kt:222`）。

因此 6 条统一用 `speakSpeed / 10` 还原成 iOS 侧的「倍率」（iOS `request.speed` 正常值 1.0），再夹到各家区间：豆包/MiniMax/MiMo/Fish `0.5～2.0`、OpenAI `0.25～4.0`、讯飞 `×5` 后夹到 `1～100`。

文本用 `{{seTtsJsonEscape(speakText)}}` 塞进 JSON body（转义 `\` `"` 和换行），避免正文里有引号时把 body JSON 弄坏；讯飞走 form 表单，用 `java.encodeURI`（= `URLEncoder.encode`，`help/JsExtensions.kt:663-669`）。

## 四、未能从源码确认的参数（需实测/后续核查）

1. **豆包 cluster 取值**。Swift 取 `resourceId`，为空则回退 `defaultModel`，而 `defaultModel` 默认是 `volc.tts_v3.default`（`DoubaoTTSProvider.swift:96`、`:23`、`TTSProviderProfile.swift:271`）。但 `api/v1/tts` 这个经典端点的 cluster 常见值是 `volcano_tts`。预设默认填了 `volcano_tts`，**源码没有给出「服务端接受哪个」的证据**，两条都可能对，需实测。填错会返回错误码而不是音频。
2. **MiniMax `GroupId`**。见 3.2：backlog 说要用，Swift 源码里没有。当前按源码直译（不加）。
3. **讯飞响应形态**。主路径（裸字节）vs 兜底路径（JSON + base64）在源码里是二选一都支持的（`XunfeiTTSProvider.swift:151-181`）。预设按主路径选了 `none`。
4. **`Packages.*` 在 `url` 的 `@js` 作用域里是否可用**。`Packages.javax.*` 在同仓库「2.阿里云语音」的 `loginUrl` 里被验证过，但那是 `BaseSource.evalJS` 的作用域；`AnalyzeUrl.evalJS` 是另一个入口，**未实测**。若报 `Packages is not defined`，把 jsLib 里的 `Packages.*` 换成纯 JS 实现（MD5/Base64 各约 30 行）。
5. **讯飞 `X-Param` 参数组合**（`auf=audio/L16;rate=16000` + `aue=lame` + `engine_type=intp65`）是否被当前版本接口全部接受，只是照抄源码，未联调。
6. **Fish 省略 `reference_id` 时是否用免费默认音色**。由 Swift「voice 为空就不发该字段」推断（`FishTTSProvider.swift:93-95`），未实测。
7. **iOS 侧语速档位与 `speakSpeed/10` 的等价性**。iOS 的 `TTSSynthesisOptions.speed` 默认 1.0、UI 刻度没在 Provider 里定义，我按「正常 = 1.0 = Legado speakSpeed 10」对齐，未逐档核对。

## 五、老用户怎么拿到新预设

### 5.1 现状机制（代码事实）

- 内置预设只在**版本升级**时导入：`DefaultData.upVersion()` → `LocalConfig.needUpHttpTTS`（`help/DefaultData.kt:24-46`、`help/config/LocalConfig.kt:151-152`）。
- 导入动作是「**全删内置项再重插**」：`importDefaultHttpTTS()` = `httpTTSDao.deleteDefault()`（`delete from httpTTS where id < 0`）+ `insert`（`help/DefaultData.kt:214-217`、`data/dao/HttpTTSDao.kt:40-41`）。
- 触发条件是**版本号比对**：`needUpHttpTTS = !isLastVersion(6, "httpTtsVersion")`。只要常量还是 `6`，老用户的库已经标记为「6=最新」，**追加 JSON 不会让任何老用户看到新条目**。
- 用户自己新增的条目（`id > 0`，如现有的 `🌈Next引擎`）不会被 `deleteDefault` 删除，也不会被覆盖。

结论：**只改 httpTTS.json，上线后只有「新装用户」和「手动恢复默认」的用户能拿到这 6 条。**

### 5.2 可选方案与成本

| 方案 | 做法 | 覆盖谁 | 代价 / 风险 | 成本 |
|---|---|---|---|---|
| **A. 什么都不做**（现状） | 只在「恢复默认」时导入 | 新装用户 + 主动恢复默认的用户 | 老用户完全看不到，等于白做 | 0 |
| **B. 升级时重导一次** | 把 `httpTtsVersion` 从 `6` 提到 `7`（`LocalConfig.kt:152` 一个常量） | 所有升级上来的老用户 | 会**连带重置**老用户对两条内置项（`1.百度` id `-100`、`2.阿里云` id `-29`）的改动——`deleteDefault()` 是按 `id < 0` 全删；自定义条目和 Next 条目不受影响 | **S**（1 行常量 + 更新日志一句） |
| **C. 合并式导入（merge）** | 新增 `insertIfAbsent`/按 id upsert 的 DAO 方法，`DefaultData` 里走 merge 分支而非 delete+insert | 所有老用户，且保留他们对内置项的修改 | 需要新 DAO 方法 + `DefaultData` 分支 + 单测；且「保留用户改动」意味着内置参数后续修正永远到不了这些条目 | **M**（约 1～2 人日） |
| **D. 让预设可单独导入** | 保持默认机制不变，把 6 条做成独立 `tts-presets.json` 放进发版说明/仓库，用户用设置页「导入朗读引擎」自己导 | 愿意动手的用户 | 仍需人工操作；但零迁移风险，且可反复发新版预设 | **S**（导出一份 json + 说明） |

注：Legado 已有 `HttpTTS.fromJsonArray` 与设置页的导入入口，D 方案不需要新代码，只需要一条 json 文件 + 一句「下载后导入」。

### 5.3 建议（结论放最后）

**建议 B 为本次落地方案，D 作为发版说明的补充，C 留作 T8 之后的中期改进。**

理由：6 条预设的价值在于「装上就有」，B 用 1 行常量把这条价值兑现给全部存量用户；它的唯一副作用是重置用户对「百度 / 阿里云」两条的改动，这两条本来就是内置示例、改的人极少，且可在更新日志里一句话说清（「内置朗读引擎已更新，如需重置请用『恢复默认』」）。C 更干净，但它把「内置预设」变成「一次性快照」——以后修一个端点参数，老用户永远收不到，反而要在别处再补一套「参数版本」机制，成本远大于表面上的 1～2 人日。

落地 B 需要改的是 `help/config/LocalConfig.kt`（`needUpHttpTTS` 版本 6→7），属于 Kotlin 侧改动，**不在 T9 的写入范围内**，需要由 T8/主分支一并处理。
