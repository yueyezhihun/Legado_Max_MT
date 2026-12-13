# 红笺墨语 Max 署名与来源声明

本项目（仓库 `yueyezhihun/Legado_Max_MT`，应用名「红笺墨语 Max」）是以下两个 GPL-3.0 项目的衍生物，
按 GNU GPL v3 的要求在此列明来源与署名。

## 一、Android 底座：阅读 Max

- 仓库：https://github.com/Suml-1/Legado_Max
- 许可证：GPL-3.0
- 上游谱系：Luoyacheng/legado-E → gedoor/legado（阅读）

本项目的构建体系、书源规则引擎（Rhino）、订阅与本地阅读、TTS 播放链路、中文排版
（`ZhLayout.kt` / `TextChapterLayout.kt` / `textBottomJustify`）均来自该项目，本项目在其上做品牌化与移植改造。

## 二、iOS 原版：红笺墨语

- 仓库：https://github.com/cloudmantou/mtsk-open-source
- 许可证：GPL-3.0-only
- 开发者 X 主页：https://x.com/cloud8813942671

Copyright © 2026 mantou and 红笺墨语 contributors.

依据 GNU GPL v3 第 7(b) 节，再分发本项目或衍生版本时，须在源代码发行包的声明文件中保留：

- 红笺墨语原项目 GitHub 仓库 https://github.com/cloudmantou/mtsk-open-source
- 开发者 X 主页 https://x.com/cloud8813942671

本项目的应用名称、应用图标（红色底 + 米白书签图形）与排版理念均移植自红笺墨语 iOS 版。

## 三、许可证

本项目整体以 **GPL-3.0-only** 分发，完整文本见仓库根目录 [LICENSE](./LICENSE)。

## 四、第三方组件

- 中文转换与 Legado 相关条目：见 `mtsk` 项目 `NOTICE-ChineseTransfer.txt` 对应的移植说明与 `assets/web/help`。
- Rhino / HtmlUnit core-js：见 `modules/rhino`。
- 各组件的许可证随源码或依赖包一并分发。
