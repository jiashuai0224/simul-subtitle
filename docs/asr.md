# 语音识别（ASR）

## Android

Android 使用 **Gemini Live 云端语音识别作为唯一 ASR 引擎**：

- 不打包、不加载 ReazonSpeech 本地识别模型。
- 16 kHz 单声道 PCM 音频通过 Gemini Live 流式发送，接收 interim/final 转写。
- 语种由 Gemini 根据音频自动判断；识别结果保留说话者实际使用的语言，再进入统一翻译队列。
- Gemini API Key 缺失或云端初始化失败时，明确提示配置/服务异常，不切换到日语或其他本地 ASR。
- 云端连接异常时不把缓存音频交给本地识别，避免错误语种字幕及重复识别。
- **Silero VAD 仍保留在本地**，只用于语音活动检测和分段，不执行语音转写。

Android Gemini 模式会将播放音频发送到 Google Gemini。详见 [隐私说明](privacy.md)。

## 桌面端（macOS / Windows）

桌面端目前仍保留 ReazonSpeech 本地离线识别实现；本次 Android 改造不改变桌面端识别路径。

