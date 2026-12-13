# 应弦 Hukori

有所触动，自有响应。

## Android 构建

推送分支或在 Actions 中手动启动 **Hukori Android**。构建使用 Linux、JDK 21 和项目固定的 Gradle 版本。包含应用源码时，默认执行发行版编译、单元测试和 Lint。独立构建请求只运行所选任务。

仓库只包含构建工具时，工作流运行 `ci/hukori/smoke`，生成不申请权限、没有业务逻辑的 `com.hewei.hukori.cismoke` 测试 APK，用于检查工具链和产物传输。

在对应的 Actions 运行页下载 **Artifacts**，保留 7 天。`receipt.json` 列出提交、运行编号、执行结果及所有文件的 SHA-256。公开产物仅用于构建验证。正式签名在本地完成，仓库不需要签名密钥、密码或额外的 GitHub Secrets。
