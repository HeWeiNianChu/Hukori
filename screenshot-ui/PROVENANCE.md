# GestureEVO 截图交互移植

来源：用户提供的 `GestureEVO-main`，GPL-3.0-only；原许可证见 `licenses/GestureEVO-GPL-3.0.txt`。逐文件原始 SHA-256 见 `docs/product/screenshot-action/gestureevo-source-hashes.json`。

`HukoriSelectionView` 从 `inspire/ui/InspireView.kt` 直接移植；`HukoriFluidRippleView` 从 `gesture/ui/FluidRippleView.kt` 直接移植；流体几何配置来自 `GestureFluidAppearance.kt`，位图引用计数来自 `ManagedBitmap.kt`；工具栏布局及三个图标来自原资源。保持虚线、填充、圆角、选区拖动与八方向调整、工具栏定位、双指取消、边缘避让及流体动画、可拖动全屏 FAB 和长按逻辑。

经用户确定不纳入 OCR、复制、分享、钉图、编辑，移除相应按钮、OCR 绘制/点击/加载分支和流体动作预测图标。框选默认确认（原版默认直接触发），可以配置松手即截。颜色跟随原版系统动态色和 Android 12 之前的 forest 明暗回退，使用同名 Material 角色；窗口配置变化时更新，应用设置页仍用 Miuix。优化：移动手势不捕获；捕获请求改为用户确认事件；原固定 delay/retry 不移植；取消/离窗撤销自有长按与动画；双指取消覆盖子控件；窗口坐标在宿主边界转换；显示尺寸改变清除未确认选区；FAB 短屏 clamp 避免负区间。

捕获、IPC、保存与生命周期由应弦原生宿主实现，不移植 JS UI。差异及真机验证状态见实施记录。
