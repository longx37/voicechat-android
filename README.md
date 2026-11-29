# VoiceChat Android

Kotlin、Jetpack Compose 与 ONNX Runtime 实现的安卓聊天和本地语音原型。当前开发版为0.4.4-preview，尚未完成跨设备兼容性验证。

## 当前功能

- 游戏式聊天界面：中间留白，底部双语台词和输入框，右侧图标操作。历史记录在同一界面展开，每条回复旁可播放或生成语音。
- API Key接入千问、DeepSeek、OpenAI及兼容接口；支持读取模型列表、手动填写模型ID，以及已适配模型的推理选项。业务空间地址可自行填写。
- 本地角色包导入、阶段限制、姓名读音副本、剧情检索、SQLite聊天记录和带原话来源的记忆。切换API模型保留本地上下文。真实时间与长间隔分段用于避免延续过期的临时活动。
- 本机文字编码、时长预测、扩散与解码，支持日文文字输入和长文自动分段。当前单段模型范围扩展至约30秒；保留旧固定句对照测试。
- 原精度模型保持加载以减少连续生成的等待；内存压力或应用进入后台时会申请释放。支持取消生成、全屏和退出。
- 本地语音由前台服务执行，界面重建和普通切换后台不会重新提交同一句。每个采样步骤和已完成分段保存断点；进程中断后重新打开应用会继续原任务。模型加载、文字编码及未完成的单个计算步骤仍需重做。
- 设置中的“语音文件”页面可查看时长、大小和对应文字，播放、删除生成文件，以及继续或清理未完成任务。删除语音保留聊天文字，模型包和参考音不在此页面管理。

手机目前使用API Key；桌面版的ChatGPT订阅登录尚未迁移。设置API并不等于能够使用ChatGPT Plus订阅额度。

## 0.4.6显示修正与设备验证

横屏输入框撑满所在行，与右侧发送按钮上下对齐；状态提示仅显示文字，横竖屏均不绘制底色。增加设备端布局检查，以及独立缓存目录内的备份恢复、写入失败回滚、旧数据库迁移和聊天重试测试，不改动用户的真实聊天、模型与录音。

下一版待办：减少近期重复的套话与动作描述，优先回应当前话题。本版尚未改变回复策略。

## 0.4.5聊天备份

设置内可导出、导入当前角色的聊天记录、自动记忆和本地备注。恢复需要相同角色与阶段，确认后替换该角色的数据，其他角色保留。恢复前自动保存一份可导出的旧记录备份；导入前会检查归档结构和记忆引用，数据库写入失败会回滚。未完成回复转为手动重试，避免自动发送API请求。

备份不包含角色设定包、API配置、声音模型、背景或语音文件。恢复后的消息不沿用旧录音引用，旧录音仍保留在语音文件页，可手动播放或删除。更换设备时需另行准备角色包和声音包。新版等待实机验证。

## 0.4.4聊天重试

聊天请求保存发送中、失败和取消状态。失败后可在历史记录手动重试；最新失败消息且输入为空时，发送图标变为重试图标。重试沿用原消息，完成后不重复请求API；进程中断只标记待重试，不自动收费重发。聊天库原地迁移到v2并保留旧文本、音频引用及记忆；旧问题的迟到记忆不能覆盖较新的事实。新版仍等待实机验证。

## 0.4.3横屏对齐

横屏右侧四按钮扩展为与对话框等高的两行两列，发送按钮占两列宽度并与输入框等高；竖屏布局保持不变。电脑端包含实际布局边界和界面重建检查；新版实机效果等待设备验证。

## 0.4.2显示更新

横屏采用紧凑对话区、图标和输入框；竖屏缩小文字并按内容收紧。设置可选择背景图片，背景保持比例填满屏幕并居中裁切，竖屏自然显示放大的中央区域。个人背景仅保存在应用私有区域，源码不附带游戏图片。

## 0.4.1稳定性更新

- 语音任务完成/失败只能从运行状态提交；已停止任务不会被迟到结果改写为完成，已完成任务也不会被停止操作或迟到失败覆盖。
- 新任务固定声音包清单签名；排队期间更换声音包会提示恢复原包或重新提交，避免静默换声音。旧版已有断点沿用其模型签名；旧版无断点且未绑定声音的未完成任务需要重新提交。
- 语音任务库从v1原地迁移到v2，保留旧任务和文件引用；重新进入应用可修复已完成任务缺失的聊天音频引用。
- 停止时已写出的结果暂不列为完成语音，删除任务缓存会等待执行结束并一并清理该任务的临时产物。

## 安装与使用

要求Android 8.0以上、ARM64。当前语音模型对内存和存储要求较高，实际速度取决于设备。

1. 构建并安装APK；主界面右侧齿轮进入设置。
2. 填写服务地址、API Key和模型ID，保存。可读取服务的模型列表，也可手动填写。
3. 可导入自己制作的角色设定ZIP；未导入时使用通用聊天设定。
4. 在“语音测试与模型导入”中导入自己导出的语音ZIP。导入完成后可在测试页输入日文，或在聊天中自动朗读回复。
5. 标准40步用于音质比较，快速8步仅供试跑。长文会分段生成，完成后合成连续音频；当前尚未实现边生成边播放。
6. 允许语音生成通知后可在通知栏查看后台进度、停止任务。普通返回桌面可以继续生成；系统强行结束进程、手动强行停止或部分厂商的后台清理仍可能中断，重新打开后恢复保存的进度。Android 15以上的媒体处理前台服务还受系统运行时长配额约束。

API设置使用Android Keystore加密保存在本机。角色资料会随正常聊天请求发送给所选API服务。模型推理在本机完成。

应用内的聊天、生成语音、模型和设置存放在应用私有区域，卸载会删除。覆盖安装可保留数据；需要保留语音测试结果时，请先使用测试页的导出功能。新版语音存放于`files/audio-library/`，任务断点存放于`files/speech-work/`；文件管理页面也包含旧版聊天语音和固定句测试结果。

目前默认CPU推理。测试辅助程序可用实际扩散图比较CPU与NNAPI，记录数值误差和各执行提供程序的算子事件；NNAPI接管部分算子并不代表整张图使用GPU，也不保证更快。尚未提供正式GPU开关。参见[ONNX Runtime NNAPI说明](https://onnxruntime.ai/docs/execution-providers/NNAPI-ExecutionProvider.html)、[QNN说明](https://onnxruntime.ai/docs/execution-providers/QNN-ExecutionProvider.html)和[Android媒体处理前台服务限制](https://developer.android.com/develop/background-work/services/fgs/service-types#media-processing)。

源码仓库不包含个人角色、姓名、剧本、模型权重、参考音、API密钥、聊天记录、设备报告或安装包。私人配置、产物及交接文档已忽略。

## 构建与检查

AGP8.7.3、Gradle8.10、Kotlin2.0.21、Compose；compile/target SDK35，min SDK26，仅arm64-v8a。使用JDK17以上与Android SDK35。

```powershell
python tools/bootstrap_sdk.py
.\tools\build.ps1
.\gradlew.bat :app:testDebugUnitTest :app:lintDebug
```

也可用Android Studio打开工程，按标准流程配置SDK。`local.properties`不入库。

## 导出自己的语音包

当前工具针对原版Irodori-TTS v4.1 Small RF与匹配的LoRA，不能直接用于MF或不兼容底模。原始权重只读，LoRA只在导出进程内合并。参考声音条件在电脑上预计算；手机接收新文本并执行文字编码、时长预测、扩散和解码。手机流程未实现SilentCipher水印。

准备可运行该模型的Irodori-TTS Python/CUDA环境，将`tools/export-config.example.json`复制为`tools/local/export-config.json`，填写自己的路径、参考音和测试文字。安装导出依赖到独立目录，不改动训练环境。下面的python应使用该TTS环境的解释器。

```powershell
python -m pip install --target tools/python-deps --no-deps -r tools/requirements-export.txt
python tools/export_benchmark.py --free-text --output-dir models/voice-local
python tools/verify_voice.py --model-dir models/voice-local
python tools/create_tokenizer_cases.py
.\gradlew.bat :app:testDebugUnitTest -PvoiceFixtureDir=你本地的模型导出目录
```

验证通过后生成`dist/voice-local.zip`。完整原精度包约2.93GB，导入时还需要解压空间，建议预留至少10GB存储。`verification.json`记录电脑数值对照，不替代实机听音。

固定句对照仍可使用不带`--free-text`的导出方式，再运行`tools/verify_benchmark.py --render`。扩散保持原版`0.999 → 0`降序时间及独立CFG。

`tools/quantize_voice.py`用于探索候选量化方案。未达到音频比较阈值时不会生成可安装包，原精度包保留。本轮候选未被采用。

## 导出私人角色包

```powershell
python tools/export_character_pack.py --desktop-dir 你自己的桌面项目目录 --character 你自己的角色ID
```

输出`dist/character-pack.zip`，包含当前阶段设定、允许的剧情片段和仅用于合成的读音规则，不包含聊天记录、记忆、API密钥或声音权重。显示台词始终保留原姓名写法。

## 上游与协议

- [Irodori-TTS](https://github.com/Aratako/Irodori-TTS)
- [ONNX Runtime](https://github.com/microsoft/onnxruntime)
- [DeepSeek思考模式](https://api-docs.deepseek.com/guides/thinking_mode/)
- [千问深度思考](https://help.aliyun.com/zh/model-studio/deep-thinking)
- [OpenAI Chat Completions](https://developers.openai.com/api/reference/resources/chat)
