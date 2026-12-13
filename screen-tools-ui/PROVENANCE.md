# 屏幕工具运行界面 / GestureEVO 移植

固定上游：GestureEVO `16b87defc3d654ccfab3a017ad0ef2a5c84418a5`，GPL-3.0-only。
`LICENSE`、`NOTICE` 保留原文；`provenance.json` 逐文件绑定原始路径、SHA-256和机械导入字节。
导入工具只追加已选源码和所引用的资源，不覆盖后续应弦改动。

本模块是**进行中的完整移植**，不代表全局复制或画板已经可运行；范围见
`docs/product/screen-tools-app-info-20261123/approved-plan.md`。两个动作必须覆盖全部相关入口后才可交付。
运行时保留原生 View 外观；动作配置用应弦共享 UI。这是用户明确例外，不扩展到其他页面。

## 与上游不同的所有权边界

- 宿主、用户、display、session由应弦注入，不借用 AccessibilityService 或其 token。
- View、窗口、编辑历史和持久 Pin 数据分别归属；取消不删除已经保存的文件。
- 位图句柄关闭后不能借仍存活的其他 owner 复活；共享图像只记一份字节预算，失败释放保留明确状态。
- 画板历史、笔画点和文字都有预算。超限拒绝整次编辑并保留原历史，不静默丢弃笔画/撤销记录。
- OCR、分词、扫码和图像编码只能由应用自有 worker 提供。本模块不依赖 ONNX/OpenCV。
- 完整 View、窗口控制、LIVE/冻结转换和逐入口测试仍在移植，不以这些原语测试冒充界面或真机验收。
