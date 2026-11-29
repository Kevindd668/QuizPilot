# 安卓手机自动答题小助手

一个 Android 端屏幕识别 + 自动作答工具。悬浮球一开，屏幕上的题目由它自己认、自己查、自己填、自己翻页。

- **不连电脑**：全部在手机上完成
- **不需要服务器**：识别与点击全离线，只有遇到没查过的题才联网
- **不吃流量**：每题 1–3 KB，比一条短视频少一个数量级

## 当前状态

`S1–S4 代码完成` — 20 个 Kotlin 文件 / 2141 行，OCR 模型已内置，编译通过，产出 `app-debug.apk`（37.3 MB）。

| 阶段 | 状态 |
|---|---|
| S0 环境 | ✅ 完成（2026-11-28） |
| S1 骨架与权限 | ✅ 代码完成 |
| S2 采集链路 | ✅ 代码完成 + 模型就绪 |
| S3 决策链路 | ✅ 代码完成 |
| S4 执行链路 | ✅ 代码完成 |
| S5 平台适配 | ⏳ 待真机标定 |
| S6 稳定与打包 | ⏳ |

**下一步**：接手机 → 按 [05-真机调试指南](docs/05-真机调试指南.md) 逐项验证。

### OCR 模型（已升级到 PP-OCRv5）

| 文件 | 大小 | 来源 |
|---|---:|---|
| `det.onnx` | 4.6 MB | PP-OCRv5 det mobile（ModelScope / RapidAI v3.10.0） |
| `rec.onnx` | 15.9 MB | PP-OCRv5 rec mobile（同上） |
| `keys.txt` | 74 KB | `ppocrv5_dict.txt`，18383 字 |

**为什么从 v4 升到 v5**：v4 在真机上把「满28周」读成「两28周」、「膝腱」读成「膝隧」，
错一个字题库就搜不到。v5 实测同样截图全部正确。

**onnxruntime 必须 ≥ 1.18**：v5 的 onnx 是 IR version 10，1.17 会报
`Unsupported model IR version: 10, max supported IR version: 9`。

**模型升级后必须重拷**：App 会把 assets 里的模型拷到 filesDir，
只判断「文件存在」会导致换了模型还在用旧的。现在按文件大小比对，不一致就重拷。

### 代码结构

| 层 | 文件 | 行数 |
|---|---|---:|
| ui | MainActivity / FloatingBall / PermissionGate | 382 |
| service | AnswerService（状态机）/ AccessService | 426 |
| engine | OcrEngine / Capturer / Structurer / Matcher / Tapper | 552 |
| data | Template / TemplateRepo / Db | 340 |
| tiku | TikuSource（三源）/ Router | 256 |
| util | LogX / Hash / Ext / Settings | 158 |
| model | Models | 27 |

### 构建环境

| 项 | 路径 / 版本 |
|---|---|
| Android SDK | `D:\Android\Sdk`（platform 34 + build-tools 34.0.0） |
| Gradle | `D:\Android\gradle-8.7` |
| JDK | Microsoft OpenJDK 17.0.9 |
| 编译命令 | `powershell scripts\build.ps1 -Task debug` |

### 已知坑

| 坑 | 现象 | 处置 |
|---|---|---|
| 中文路径 | AGP 报 `project path contains non-ASCII characters` | `gradle.properties` 加 `android.overridePathCheck=true` |
| BuildConfig | AGP 8.x 默认不生成，引用即 `Unresolved reference` | `buildFeatures { buildConfig = true }` |
| gradle 官方源 | `services.gradle.org` 国内不通，下载卡死 | 改用腾讯镜像 `mirrors.cloud.tencent.com/gradle/` |

## 首版覆盖平台

| 平台 | 端 | 识别策略 |
|---|---|---|
| 问卷星 | 浏览器 / App 内 H5 | OCR 主干 |
| 学习通 | App 作业 / 章节测验 | OCR 主干 |

**首版不含**：学习通考试、雨课堂考试及任何带防截屏机制的平台（详见方案 §1.2）。

## 目录

```
安卓手机自动答题小助手/
├─ README.md                    本文件
├─ docs/
│  ├─ 01-开发方案.md             主方案：目标、架构、阶段、验收
│  ├─ 02-技术选型与复用.md        依赖清单、开源项目复用策略、许可证
│  ├─ 03-模块设计.md             13 个模块的接口与代码骨架
│  └─ 04-模板规范.md             平台模板 YAML 规范
├─ templates/                   平台模板（可直接热加载）
│  ├─ wjx-web.yaml              问卷星网页
│  ├─ wjx-app.yaml              问卷星 App
│  └─ chaoxing-homework.yaml    学习通作业
├─ app/                         Android 工程（待创建）
└─ scripts/                     开发与调试脚本
```

## 快速理解这套东西

三条链路，一段比一段短：

```
屏幕 → 截图 → OCR → 切题 → 查库 → 对齐 → 点击 → 翻页
```

- **采集**：MediaProjection 单帧截图（150ms）
- **认识**：RapidOCR 离线识别 + 区域切分（420ms）
- **决定**：本地缓存 → 免费源 → 付费源（2ms / 300ms / 800ms）
- **执行**：归一化坐标 → dispatchGesture（120ms）

单题端到端 **0.8–3.7 秒**。

## 从哪读起

1. 想知道做成什么样 → `docs/01-开发方案.md` §2
2. 想知道怎么实现 → `docs/01-开发方案.md` §3–§7
3. 想知道用什么现成的 → `docs/02-技术选型与复用.md`
4. 要开始写代码 → `docs/03-模块设计.md`
5. 要加新平台 → `docs/04-模板规范.md`
