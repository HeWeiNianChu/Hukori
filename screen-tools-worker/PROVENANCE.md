# 屏幕工具 / 应用自有处理模块

本模块只能由应弦应用的专用 worker 使用；`hook-xposed` 和 `screen-tools-ui` 不得依赖它。
它没有系统进程初始化器，不复制原版会杀死整个进程的 OCR Service，也不复制其无界请求队列。
原始来源和许可证见 `provenance.json`，固定 GestureEVO 提交与 UI 模块相同。

- **OCR（已从主包剥离）**：原内置的 PaddleOCR / RapidOCR PP-OCRv5 模型、ONNX Runtime 1.28.0 与 OpenCV 4.12.0 已于 2026-12-09 从主包移除以缩减 APK 体积（减少 ~40 MB APK / ~70 MB 解压占用）。主包仅保留 `HukoriOcrProvider` / `HukoriOcrEngine` / `OcrRequest` 扩展契约，未安装扩展包时返回 `OcrExtensionUnavailableException`。完整架构与扩展包对接规范见 `docs/ocr-extension-externalization.md`。
- 词典及分词算法：沿用原字典/HMM和 Unicode、URL、数字规则；应用 worker 拥有字典，退出释放引用，无额外全局线程。
- 扫码：ZXing 3.5.3；保留在主包中，实际请求生命周期、IPC 与输出端口按既定协议运行。
