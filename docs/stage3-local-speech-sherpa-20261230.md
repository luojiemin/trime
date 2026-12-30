# 阶段 3：sherpa-onnx 本地离线语音识别（2026-12-30）

## 1. 依赖、模型与许可
- 官方运行库：`com.github.k2-fsa.sherpa-onnx:sherpa-onnx:v1.13.5`（JitPack 官方 AAR，Apache-2.0；`proguard-rules.pro` 已加 `com.k2fsa.sherpa.onnx.**` keep）。沿用 `-PBUILD_ABI=arm64-v8a` 分包，APK 内只含 `lib/arm64-v8a/` 下 `libonnxruntime.so`、`libsherpa-onnx-c-api.so`、`libsherpa-onnx-cxx-api.so`、`libsherpa-onnx-jni.so`（未压缩共约 34MB，APK 净增约 13MB）。
- 首选模型：流式中英双语 Zipformer `sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20` int8（`OnlineRecognizer` + `OnlineStream` 真流式，`greedy_search`、`enableEndpoint=false` 保证松手一次性出全文上屏）。文件组合按官方 demo 建议：int8 encoder + fp32 decoder + int8 joiner + `tokens.txt`（共 199.1 MB，不进 Git、不进 APK assets，放在应用私有目录 `files/asr-models/<MODEL_ID>/`）。
- 官方来源与逐文件 SHA-256（均已实测下载核对）：
  - 模型卡（`apache-2.0` 标注）：`https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20`（上游说明模型训练于社区内部数万小时数据集）。官方 GitHub tar 包：`https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20.tar.bz2`。
  - `encoder-epoch-99-avg-1.int8.onnx`（181,895,032 B）：`8fa764187a261844f859d7143ebaa563af5d10adfece4c18a8f414c88cba2a9b`
  - `decoder-epoch-99-avg-1.onnx`（13,876,452 B）：`2e3b5ec371f8899ee6acd829fd753ba45772df57a91bdf37cde3136354e7db7d`
  - `joiner-epoch-99-avg-1.int8.onnx`（3,228,404 B）：`1ed689c5ed19dbaa725d9d191bb4822b5f4855a39e1ffd28cbc1f340d25b2ee0`
  - `tokens.txt`（56,317 B）：`a8e0e4ec53810e433789b54a5c0134a7eaa2ffca595a6334d54c00da858841d3`
- 关键集成细节（踩坑实证）：sherpa-onnx v1.13.5 `OnlineRecognizer(assetManager, config)` 源码 `init` 在 `assetManager != null` 时调用 `newFromAsset`（把模型路径当 APK assets 相对路径读，打开失败直接 C++ `exit(-1)`，实测 `exit-info` 记录 `EXIT_SELF status=255`）。从私有目录绝对路径加载必须传 **`assetManager = null`**（走 `newFromFile`），已修正两处构造调用。

## 2. 设置与使用
- 入口：主界面「Voice / speech recognition」（语音 / 语音识别）：
  - 「语音识别引擎」ListPreference：`system`（系统识别服务 SpeechRecognizer，默认）/ `sherpa_local`（本地离线识别 sherpa-onnx）。`voice_engine` 存于 `AppPrefs.Voice.ENGINE`。
  - 语言偏好 `voice_language`（`中文+英文` 默认 / `仅中文` / `仅英文`）保持可选并在面板展示；中英双语 Zipformer 本地模型本身中英混合识别。
  - 模型管理按钮：`下载本地模型到应用私有目录`（从 HF 官方 resolve URL 逐文件下到 `.part`，SHA-256 匹配后才原子替换入库）、`从本地文件夹导入模型（SAF 目录选择）`（SAF 选包含 4 个模型文件的目录，逐文件核对字节数与 SHA-256）、`重新校验本地模型 SHA-256`（清缓存重算哈希）、`运行本地模型音频文件基准测试`（读取 `files/asr_bench/cases.txt` + WAV，输出同目录 `asr_bench_report.json`，记录样例文本、CER/WER/混合 token 错误率、RTF、加载耗时与 PSS）。
- 交互不变量：空格短按仍输入空格；**空格长按进入语音并立即开始识别**。停止采用最终结果一次性 `commitText`；取消/返回打字键盘/切 Mode/切后台/关键盘全部停麦且不上屏；`VoiceSessionLogic` 仍是唯一裁决者，迟到回调被 `sessionActive` 与引擎内部 `generation` 双重拦截。
- 错误可见（红字显示在语音面板）：模型未下载/缺失、大小不符或截断损坏、SHA-256 不匹配、`RECORD_AUDIO` 拒绝、AudioRecord 初始化/读取失败、`OutOfMemoryError`、识别异常。内存与解码均在 worker 单线程执行，不卡主线程；释放模型排队到同一 executor 尾部防止 native use-after-free。

## 3. 顺带修复的真实入口缺口（空格长按）
- 排查中发现此前任务只在 `preset_keyboards.default` 绑了 `{click: space, long_click: Ime_mode_voice}`，但 `KeyboardWindow.smartMatchKeyboard()` 对字母数字 alphabet 方案实际选中 `qwerty0`/`qwerty_`/`qwerty`（这些预设的空格原来没有 `long_click`，实测长按空格只高亮不进语音）。
- 已给 `qwerty0`、`qwerty_`、`qwerty` 的 `space` 补上 `long_click: Ime_mode_voice`（宽度、键序、其他按键全部不动，`code` 代码键盘不动），并新增 `SpaceVoiceLongPressTest` 单测防止回归。改主题后需 Deploy 同步到 `shared/trime.yaml`（测试已执行 Deploy 验证）。

## 4. 测试与结果摘要
- JVM 单测：新增 `SherpaStage3Test`、`SpaceVoiceLongPressTest`（WAV 解析/重采样、CER/WER/混合 token 指标、模型规格元数据、迟到错误不覆盖取消态、四打字预设空格绑定），连同阶段 4 安全闸单测全绿，`spotlessCheck` 与 `assembleDebug` 通过。
- 红魔 `912530910A33` 真机实测（隔离环境、不读个人内容）：
  - 模型缺失与损坏（`tokens.txt` 截断到 1024B）均红字拒绝且 `dumpsys audio` 确认未开麦；恢复后 SHA-256 校验按钮确认 `4/4` 匹配。
  - 5 条 WAV 离线文件识别（2 条官方模型包样本 + 3 条系统本地 TTS 合成已知文稿，无人采集真人声音）：平均 RTF=0.1636、模型加载 1733ms、加载前后 PSS 147367KB→492197KB；其中合成中文 `bench_zh.wav` CER=0.0000（逐字精确匹配）、合成英文 `bench_en.wav` WER=0.0000（大小写归一后逐词精确匹配）；官方混合样本 `1.wav` CER=0.1071；本地 TTS 拼接混合样本 `bench_mix.wav` 把 `WeChat message` 识成 `WHICH MESSAGE`（混合段部分错误，如实记录）；`0.wav` 因官方文档代码块的参考文本属于英文单语仓库同名文件导致参考错配，未据此声称其 CER 通过，原始结果全部保留在 `redmagic-ai-s3-asr-bench-report.json`。
  - 真麦链路：空格长按 0.50s 开麦收音、收音期间 partial 不进正文、取消停麦不上屏、停止收敛结果（安静环境下 `识别结果为空，未上屏`，未伪造真人转写）、Back/切走立即停麦、权限拒绝红字原因可见（因先前拒绝记录触发 `USER_FIXED` 走立即拒绝分支）、重新授权后本地收音恢复、切回系统引擎收音与取消正常、自安装后无新增 native crash/ANR。
  - 未实测/待主人事项：① 真人麦克风自然口语转写上屏仍需主人开启本地引擎后亲口说一句验收；② 应用内在线下载与 SAF 目录导入按钮已实现（含 `.part` 与 SHA-256 原子入库），本轮真机模型通过 `adb` 预置到私有目录后验证，按钮的完整大流量下载与系统 SAF 目录选择器全流程留作主人手动体验项（代码路径经单测与编译验证）。
