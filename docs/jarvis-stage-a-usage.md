# 贾维斯阶段 A 使用说明：半双工语音对话与系统相机/相册视觉

## 1. 入口与范围

在屏幕助手悬浮球面板工具行（横向可滚动）新增三个入口（均支持遮挡点击防护 `filterTouchesWhenObscured`）：

- **语音对话**：展开/收起半双工语音对话区。
- **拍照问图**：调起系统相机应用拍照（`ACTION_IMAGE_CAPTURE` + 私有缓存 `FileProvider` URI）。
- **相册选图**：调起 Android 系统 Photo Picker（`ACTION_PICK_IMAGES`，Android 13 以下回退 `ACTION_GET_CONTENT`）。

本阶段只交付 A1/A2（半双工语音与本地 TTS）与 A4（相机/相册单图视觉）；**不实现常驻关键词唤醒（KWS）**、不实现持续前台麦克风服务、不实现工具自动执行、个人记忆或通知监听（属阶段 B–D）。

## 2. 半双工语音对话规则

- 状态循环严格为 `IDLE → LISTENING → THINKING → SPEAKING → IDLE`，同一时刻麦克风和 TTS 绝不同时工作。
- 点「开始说话」进入聆听（`LISTENING`）；再次点「停止收音」结束本次收音，ASR 最终文本进入统一 `AiSessionRunner`（同一会话 ID 连续追问），结果只存脱敏文字历史（标签 `[语音对话]`，不存任何音频）。
- 模型流式回答实时显示在面板文本区；开启「播报」时回答完成后用系统 TTS 朗读（最多前 600 字），播报前强制再次停麦并作废 ASR 代次回调。
- **播报结束绝不自动开麦**：回到 `IDLE` 后必须用户再次点击「开始说话」才继续下一轮。
- **打断与取消**：
  - 播报中点「打断并待机」、点「停止播报」、点屏幕空白或提交新问题，都会先停止 TTS；打断那一下只停播报，不会顺带开麦。
  - 点「取消会话」、关闭面板、切换应用窗口、锁屏、切到「问历史」或退出屏幕助手，都会立即取消在途 AI 请求、停麦、停 TTS、释放 ASR/TTS 并清理回调。
- **静默超时与收尾超时**：`LISTENING` 下 15 秒无语音结果自动停止收音（只回 `IDLE`，不发送空问题）；点停止收音后等待 ASR 最终结果的上限为 **8 秒**（`awaitingAsrFinal` 状态），超时即取消并释放麦克风/会话，迟到结果一律丢弃；拔耳机等 `AUDIO_BECOMING_NOISY` 事件立即在主线程停 TTS 并回到 `IDLE` 不开麦。本地模型完整 SHA-256 校验只在后台线程执行，并以文件签名 + 10 分钟 TTL 缓存复用，连续语音轮之间复用已加载本地 ASR 模型（90 秒闲置或取消会话时释放），不在主线程算大文件哈希或每轮重载模型。
- **权限**：只复用原有 `RECORD_AUDIO`；未授权时弹系统授权页，授权后需用户再次点击「开始说话」，不自动开麦。
- **离线 TTS 铁律**：`TextToSpeech` 懒初始化，仅从 `isNetworkConnectionRequired == false` 的本地语音包中挑选匹配语言的 Voice，并传入 `KEY_FEATURE_NETWORK_SYNTHESIS="false"`；没有本地离线语音包或初始化/合成失败时**绝不静默走云端 TTS**，而是保留文字回答并在状态栏说明原因。支持 0.8x / 1.0x / 1.2x 语速与 `自动/中文/English` 朗读语言（自动跟随回答中英文）。
- **TTS 省电与隐私**：TTS 与 ASR 在对话空闲 **90 秒**（60–120s 窗口内）自动释放（TTS `shutdown()` 并注销广播；本地 ASR 释放原生模型）；监听 `AUDIO_BECOMING_NOISY`（拔耳机立即停播，防外放泄密，接收器使用 `RECEIVER_NOT_EXPORTED`）。

## 3. 相机与相册视觉规则

- **零新增权限**：不声明 `CAMERA`、不声明 `READ_MEDIA_IMAGES`/`READ_EXTERNAL_STORAGE`/`ACCESS_MEDIA_LOCATION`，不写入公共相册/DCIM。
- **相机临时路径**：系统相机照片只写私有 `cache/jarvis_camera_tmp/` 的 scoped `FileProvider` URI（临时授予相机应用写权限，用完撤销并删除文件）。
- **外部相机/选图会话保留策略（`ExternalCapturePolicy`）**：显式记录 `inFlight`、`requestId` 与启动单调时钟起点，超时上限 **120 秒**。跳转期间只保留系统相机/PhotoPicker/文档选择器/本进程代理与 SystemUI 窗口对应的会话并临时隐藏面板；返回时只接受**匹配 `requestId`** 的结果并恢复面板（旧请求迟到结果一律丢弃并清理其临时文件）；用户按 Back/取消、120 秒超时或切到任何非预期第三方应用窗口，都会立即清理 pendingRequest、删除临时文件并安全关闭会话面板，不残留隐藏会话。
- **读取安全**：仅允许系统返回的 `content` URI（相册路径拒绝本包自指 URI，防自窃密）；输入上限 **10MB**（流读取超限即停）、像素上限 **50MP**、只接受 JPEG/PNG/WebP/HEIC 魔数；解码后处理旋转（EXIF 1–8 方向角）→ 最长边缩放到 **≤1280px** → JPEG 质量 85/72/58 阶梯压缩 ≤1.5MB → `stripJpegExifSegments` 再剥一次元数据 → 原始字节 `fill(0)`、临时文件 `finally` 删除、预览图用后从内存释放。
- **本地预览 + 显式确认发送**：拍照/选图后只显示本地缩略图、尺寸与「已去EXIF · 未发送」提示（0 AI 请求、0 历史写入）。点击 `OCR / 解释 / 翻译 / 总结` 或「按下方问题提问/追问」才发送给当前所选 Provider 的视觉端点（**不静默跨厂商切换**；视觉模型请求经 `image` 通道，历史 `storeUserText` 只写动作、尺寸与脱敏问题，原图与 base64 永不入历史；后续追问为纯文字轮）。
- **敏感拦截**：入口开启前和发送前均过 `ScreenSafetyGate`（密码框、`NO_PERSONALIZED_LEARNING`、`FLAG_SECURE`、默认+自定义黑名单、锁屏、无痕标记）；拦截即清除本地图片字节，**0 网络、0 历史入库**。图像与图内文字在系统提示词中声明为不可信参考资料，防止图片 OCR 提示注入。

- **外部采集会话保留补充边界**：除系统相机/PhotoPicker/本进程代理与 SystemUI 外，同时豁免发起时的原宿主包名 `originHostPackage`，避免从相机直接切回原宿主 App 被误判为陌生第三方窗口而丢失结果；调起代理抛异常时立即清理临时文件与回调并恢复面板可见。相机 URI 仅通过 `Intent.clipData` 与读写 URI 权限 flag 由系统按目标授权（不遍历包名手动 `grantUriPermission`），`MODE_CAMERA` 只接受本请求私有 `cameraUri`。
- **熄屏与点屏中断接线**：服务以 `RECEIVER_NOT_EXPORTED` 监听 `ACTION_SCREEN_OFF`，熄屏即关闭面板并释放语音/视觉/网络会话；`ScreenTapped` 已接到面板背景与语音状态/转写文本的非消费触摸监听，朗读中点面板非按钮区域立即停 TTS 回 IDLE 且不开麦。
- **迟到轮次与资源回收加固**：语音与视觉 `runTurn` 均传 `generation`/轮次序号绑定的 `isStale`，取消后的迟到流片段与最终结果既不回调上屏也不写历史；同 `kind` 本地 ASR 引擎跨轮复用（哈希仅在缓存非新鲜时后台重算并记录时间戳，不做滑动续期），`onTrimMemory` 在 IDLE 态立即释放 ASR；所有 `debug*` 注入入口均带 `BuildConfig.DEBUG` 守卫。

## 4. 已知边界与手动验收项

- **真人语音未在自动化中虚构**：自动化仅验证了权限弹窗不自动开麦、真实 `SpeechRecognizer` 开麦与取消释放、显式标注的合成文本走真实 Kimi + 系统 TTS 链路；真人说话识别准确率与方言/噪声表现需主人手动实测。
- **本地 ASR** 沿用 `voice.engine` 偏好：选择 `sherpa` 时需本地模型已下载就绪，否则提示未就绪并 0 开麦；默认走系统 `SpeechRecognizer`。
  - **真机经验（vivo V2244A Android 14）**：从无障碍悬浮面板调用 vivo 部分系统 `SpeechRecognizer` 组件会返回 `ERROR_INSUFFICIENT_PERMISSIONS=9`（错误原文已清晰显示在面板状态栏且立即释放不崩溃）；在「设置 → 语音」切到本地 sherpa（本机已下载 Zipformer / SenseVoice 等模型）时真实开麦 `AudioRecord`、停止收音解码与「取消会话」立即释放均实测正常。用本地离线 ASR 也更符合隐私优先原则。
- **离线 TTS 可用性取决于系统语音包**：若手机未安装中文/英文离线语音包，文字回答仍完整保留，界面明确提示无本地离线语音包，绝不偷偷上云。
- **图片模型能力取决于当前 Provider/模型**：若所选模型端点不支持多模态，界面显示真实错误码并释放原图字节，不自动切换厂商。
