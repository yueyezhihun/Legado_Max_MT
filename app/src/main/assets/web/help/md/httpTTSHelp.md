# 在线朗读规则说明

- tts源可用的函数请去`jsHelp`文档中查看
- 在线朗读规则为url规则,同书源url
- js参数

```
speakText //朗读文本
speakSpeed //朗读速度,5-50
```

- 例:

```
http://tts.baidu.com/text2audio,{
    "method": "POST",
    "body": "tex={{java.encodeURI(java.encodeURI(speakText))}}&spd={{String((speakSpeed + 5) / 10 + 4)}}&per=5003&cuid=baidu_speech_demo&idx=1&cod=2&lan=zh&ctp=1&pdt=1&vol=5&pit=5&_res_tag_=audio"
}
```

## 音频解码方式（audioDecode）

有些服务商不直接返回音频字节，而是返回一段 JSON，音频以文本形式放在某个字段里。这类服务商必须填「音频解码方式」，否则会被当成「服务器返回错误」。

| 取值 | 含义 | 典型服务商 |
|---|---|---|
| 留空 或 `none` | 响应体就是音频字节，原样使用 | 百度、阿里云、OpenAI 兼容、Fish Audio |
| `base64` | 字段内容是 base64 文本（URL-safe 变体也支持） | 豆包（火山）、小米 MiMo、讯飞在线 |
| `hex` | 字段内容是十六进制文本 | MiniMax |

只填本项、不填「音频字段 JSON 路径」时本项不生效（因为根本不去解析 JSON）。响应体本身是裸音频时请保持留空。

## 音频字段 JSON 路径（audioJsonPath）

从 JSON 响应里取出音频字段的路径，写法与书源里的 JSONPath 相同（`$` 表示根，`[0]` 表示数组第一个元素）：

- 豆包（火山引擎）：`$.data`，解码方式 `base64`
- MiniMax：`$.data.audio`，解码方式 `hex`（hex 体积是音频的两倍，长段文本响应会变大）
- 小米 MiMo：`$.choices[0].message.audio.data`，解码方式 `base64`
- 讯飞在线：`$.data`，解码方式 `base64`

填了本项后，即使服务商把响应头写成 `application/octet-stream`（或干脆不写 Content-Type），只要响应开头是 `{` 也会按 JSON 解析——应用只读开头一小段判断，不会把整段音频读进内存。

本项留空表示「不解析 JSON」。路径填错或该字段取不到值时，日志（错误日志）里会有 `tts下载错误` 记录，带 `audioJsonPath` 与响应原文片段（已截断），可据此对照改正。

- 豆包例（响应形如 `{"code":3000,"data":"<base64 音频>"}`）：

```
audioDecode: base64
audioJsonPath: $.data
```

- MiniMax 例（响应形如 `{"data":{"audio":"<hex 音频>"}}`）：

```
audioDecode: hex
audioJsonPath: $.data.audio
```


