# VoiceChat Android · 语音验证原型

使用 Kotlin、Jetpack Compose 和 ONNX Runtime，在 Android 手机上验证本地语音模型的生成速度、内存占用和听感。

当前上传为开发快照：固定句语音验证曾通过构建、4项采样测试及电脑端完整音频数值对比；0.1.1的旋转修复仍在验证，尚未发布为完成版。任务与界面状态已移到 ViewModel，但最近10项回归仍有1项结果恢复界面检查未通过。系统结束进程时，尚未完成的任务会中止。

## 功能与限制

手机实际执行扩散采样与音频解码，可以播放生成结果，导出 WAV 和测试报告。测试文字、参考音及条件 KV 在电脑上预先计算，测试句由本地导出的测试包指定。

这仍是固定句验证，尚未支持自由输入文本，也不包含手机端文字编码耗时。当前使用 FP32、CPU 推理，尚未量化或使用 GPU/NPU。聊天 API、角色配置、剧情检索及记忆功能尚未迁移到手机端。

## 手机使用

1. 自行构建并安装 `app/build/outputs/apk/debug/app-debug.apk`。
2. 按下方步骤用自己的兼容模型导出 `dist/voice-benchmark.zip`，将测试包放入手机。
3. 打开“VoiceChat语音验证”，选择“导入语音测试包”，等待解压与 SHA-256 校验。
4. 先用“快速8步”试跑，再用“标准40步”比较声音。8步可能降低音质。
5. 完成后播放结果，或通过“导出语音和测试报告”保存到自己选择的位置。

要求 Android 8.0 以上、ARM64 设备。是否能顺利生成还取决于设备内存和模型大小，目前未完成跨设备兼容性验证。FP32 测试包可达约1.6GB，导入时会同时占用 ZIP 与解压文件的空间，建议至少预留5GB存储空间。

运行时结果保存在应用私有目录，卸载应用会删除这些数据。需要保留时请先导出。旋转修复尚未验收，旧版 APK 可能在旋转后失去界面上的结果入口。应用没有网络权限；手机验证版尚未实现桌面流程的 SilentCipher 水印。

## 构建

工程使用 AGP 8.7.3、Gradle 8.10、Kotlin 2.0.21、Compose、ONNX Runtime Android 1.22.0；compile/target SDK 35，min SDK 26，ABI 为 arm64-v8a。

可用 Android Studio 打开工程并配置 JDK 与 Android SDK，也可在 Windows 设置 `JAVA_HOME` 后运行：

```powershell
python tools/bootstrap_sdk.py
.\tools\build.ps1
.\gradlew.bat :app:testDebugUnitTest :app:lintDebug
```

`bootstrap_sdk.py` 准备工程内的 SDK；`build.ps1` 使用本机 JDK 或 PATH 中的 Java，并生成不入库的 `local.properties`。直接使用 Android Studio 时可按其标准流程设置 SDK。

`BenchmarkEngine.kt` 负责导入、推理、音频及报告；`EulerSampler.kt` 维护降序采样与独立 CFG 更新；`BenchmarkViewModel.kt` 持有任务、状态和播放资源。

## 使用自己的模型导出测试包

当前导出流程针对原版 Irodori-TTS v4.1 Small 与匹配的 LoRA。适配器必须与底模结构一致，不能直接套到 MF 或其他不兼容底模。导出时只在进程内合并，不覆盖原始权重。源码仓库不包含模型、适配器、参考音或游戏素材，使用者需自行准备有权使用的资源。

1. 准备可运行兼容 Small 模型的 Irodori-TTS Python 环境及 CUDA 设备。
2. 复制 `tools/export-config.example.json` 到 `tools/local/export-config.json`，填写自己的运行库、底模、适配器、编解码器、参考音及测试文字。`tools/local/` 已忽略，不上传个人设置。
3. 在独立目录安装导出依赖，再用自己的 TTS 环境 Python 执行工具。下面的 `python` 应替换为该环境的解释器。

```powershell
New-Item -ItemType Directory -Force tools/local
Copy-Item tools/export-config.example.json tools/local/export-config.json
# 编辑本地配置后执行：
python -m pip install --target tools/python-deps --no-deps -r tools/requirements-export.txt
python tools/export_benchmark.py --config tools/local/export-config.json
python tools/verify_benchmark.py --render
```

导出脚本默认离线加载本地缓存，需预先备齐运行库依赖及模型。Windows 如需额外 DLL 搜索目录，可在本地配置的 `dll_directories` 中设置。

默认导出目录为 `models/voice-benchmark`。工具将复数 RoPE 换成等价实数运算，并检查原始 PyTorch 数值。验证通过后生成 `dist/voice-benchmark.zip`；完整采样使用 `0.999 → 0` 时间顺序，音频对比使用添加水印前的解码输出，报告位于导出目录的 `verification.json`。`--quick` 只进行快速检查，不生成分发包。

模型、APK、训练数据、密钥、个人配置、交接文档、设备报告和生成音频均不纳入源码仓库。

## 上游资料

- [Irodori-TTS](https://github.com/Aratako/Irodori-TTS)：模型及 LoRA 运行接口。
- [ONNX Runtime](https://github.com/microsoft/onnxruntime)：Android 推理运行库。
