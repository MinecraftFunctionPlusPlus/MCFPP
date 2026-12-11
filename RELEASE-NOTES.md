# MCFPP 0.2.0

本版需要 **JDK 25**。配套的 [IDEA 插件和独立语言服务器 0.7.0](https://github.com/Alumopper/mcfpp-language-support/releases/tag/v0.7.0) 单独提供。

## 从 26m11a 升级

- 新增向量类型和实体池，改进枚举、可空字段和 NBT 投影的编译。
- 支持引用原版数据包和资源包，按目标版本处理覆盖目录。
- 改进源码测试的世界配置、解析诊断和库导出。
- 新增 `mcfpp submit --dry-run`。可以先在本地检查库描述文件和 ZIP。导出 Kotlin MNI 绑定时，命令还会生成配套的 `-mni.jar`。详见[库提交指南](https://github.com/MinecraftFunctionPlusPlus/MCFPP/blob/v0.2.0/docs/library-submission.md)。

## 安装与校验

Windows 下载 `mcfpp-0.2.0.zip`，Linux 和 macOS 下载 `mcfpp-0.2.0.tar.xz`。完整解压后，将发行目录的 `bin` 加入 PATH，运行 `mcfpp --version` 确认版本。详见[安装说明](https://github.com/MinecraftFunctionPlusPlus/MCFPP/blob/v0.2.0/INSTALL.md)。

| 文件 | 用途 |
| --- | --- |
| `MCFPP-0.2.0.jar` | 可用 `java -jar` 直接启动的编译器 |
| `MCFPP-0.2.0-sources.jar` | JVM API 源码，供 IDE 查看和跳转 |
| `mcfpp-0.2.0-source.tar.xz` | 构建本版使用的源码快照 |
| `SHA256SUMS`、`release-manifest.json` | 下载校验值和发行清单 |

## English

MCFPP 0.2.0 adds vector types, entity pools, vanilla pack dependencies and overlays. It improves source test worlds and library exports. Use `mcfpp submit --dry-run` to inspect a library package, including its MNI provider JAR when applicable.

Install JDK 25, extract the ZIP on Windows or the tar.xz archive on Linux and macOS, then add the extracted `bin` directory to PATH. Run `mcfpp --version` to check the installation. The [IDEA plugin and standalone LSP 0.7.0](https://github.com/Alumopper/mcfpp-language-support/releases/tag/v0.7.0) are available separately.
