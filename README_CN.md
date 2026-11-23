<picture>
  <source media="(prefers-color-scheme: dark)" srcset="./docs/assets/mcfpp-banner-dark.svg">
  <source media="(prefers-color-scheme: light)" srcset="./docs/assets/mcfpp-banner-light.svg">
  <img alt="MCFPP" src="./docs/assets/mcfpp-banner-light.svg" width="560">
</picture>

**面向 Minecraft 数据包的静态类型、面向对象编程语言。**

[English](./README.md) · [官方文档](https://www.mcfpp.top) · [发行说明](./RELEASE-NOTES.md) · [IDE 插件](https://github.com/Alumopper/mcfpp-language-support)

---

写几条原版 `mcfunction` 命令很简单，但玩法一复杂，数值公式、条件分支、循环和数据结构就会很快演变成满屏幕的临时记分板、storage 路径和拆得零碎的函数文件。

MCFPP 让你用熟悉的类 C 语法来写数据包——直接写变量、函数、泛型、`data` 模板，也可以随时混写原版命令；底层的记分板分配、控制流拆解和命令优化交给编译器统一处理，最终输出标准的原版 Minecraft 数据包。

> 项目目前处于 **0.1.0 早期开发阶段**，语法细节与标准库仍在持续完善中。

## 语法一览

### 函数、控制流与内联命令

普通表达式与原版命令可以直接混写。以 `/` 开头的行会作为原版命令执行；需要连续写多条命令时，可以用 `/{ ... }` 命令块，支持 `${表达式}` 插值，块内再以 `/` 开头即可切回普通 MCFPP 语句：

```mcfpp
func greet(kills: int) {
  var points = kills * 5 + 10
  if points >= 100 {
    @s.withEntityCtx { actor ->
      /{
        give @s minecraft:diamond 1
        say Points: ${points}
      }
    }
  }
}
```

### 数据模板、属性访问器与泛型

用 `data` 封装字段和方法，支持属性 `get` / `set`、构造函数以及编译期泛型（`<T>` 为类型参数，`<N: int>` 为只读值参数）。共享抽象契约使用 `abstract data`，文档注释使用 `///`（支持 Markdown，可用 `mcfpp doc` 导出离线文档）：

```mcfpp
/// # Box
/// 带类型参数的泛型容器。
data Box<T> {
  var value: T

  new(value: T) {
    return { value }
  }

  public func show() {
    print(this.value)
  }
}

data Counter {
  var doubled: int {
    get { return field * 2 }
    set { field = value }
  }

  new(initial: int) {
    return { doubled: initial }
  }
}
```

### 面向不同 Minecraft 版本编译

在 `mcfpp.toml` 中指定目标版本（例如 `version = "26.3"`），标准库会自动按目标版本选择对应的编译产物；目标为 `26.3` 时浮点运算自动切换为原生数值提供器与 NBT float。同一套代码也可用 `#if` 条件编译适配多个版本：

```mcfpp
#if MC >= 26.1
func versionTag() {
  /say Running on 26.1+
}
#elif MC >= 1.21.6
func versionTag() {
  /say Running on 1.21.6 - 1.21.8
}
#else
func versionTag() {
  /say Running on an older version
}
#endif
```

## 快速开始

1. **安装 JDK 25+**，完整解压 `mcfpp-0.1.0.zip`（Windows）或 `mcfpp-0.1.0.tar.xz`（Linux/macOS），配置 `JAVA_HOME` 并将解压目录下的 `bin` 加入 `PATH`。新开终端运行 `mcfpp --version` 确认生效，详细步骤见 [INSTALL.md](./INSTALL.md)。
2. **初始化并构建工程：**

```sh
mcfpp init hello
cd hello
mcfpp build
```

其他常用命令与配套工具：
- `mcfpp init hello --mni` — 创建包含 Kotlin MNI 宏与 Kotlin 测试的工程
- `mcfpp doc` — 从 `///` 注释导出离线 HTML / JSON API 文档（见 [API 文档导出](./docs/documentation.md)）
- 编辑器支持（IntelliJ IDEA 插件与 VS Code / LSP）见 [mcfpp-language-support](https://github.com/Alumopper/mcfpp-language-support)

## 文档索引

- [MCFPP 官网与 API 文档](https://www.mcfpp.top)
- [统一工程与 CLI 使用指南（`mcfpp.toml` / `mcfpp-packages.json`）](./docs/cli.md)
- [标准库开发指南（含可运行玩法示例）](./docs/standard-library.md)
- [类型系统规范](./docs/type-system/specification.md) · [语法与类型迁移指南](./docs/type-system/migration.md)
- [ScoreRef / NBTRef 引用值用法](./docs/type-system/reference-values.md)
- [Kotlin MNI 宏与原生扩展](./docs/mni/README.md)
- [预编译库样例](./examples/libraries/README.md) · [编译器桥接与标准库目标配置](./docs/library/compiler-bridge.md)
- [26.3 原生浮点后端说明](./docs/float-providers-26.3.md)
- [编译器工程维护指南](./docs/compiler-architecture.md)

## 从源码构建

需要 **JDK 25+**，以及 [CLI 指南](./docs/cli.md#从源码构建-cli) 中说明的 Mcfpm SDK 环境。

```sh
# 日常快速本地打包（跳过发行压缩）
./gradlew shadowJar
./gradlew installShadowDist

# 构建压缩后的发行包 -> build/releases/0.1.0
./gradlew release
```

Windows 下将 `./gradlew` 替换为 `.\gradlew.bat`。

## 相关工程

- [MCSharp](https://github.com/Voziv/MCSharp) — 基于 C# 的数据包开发库（现已停止维护），MCFPP 的部分早期设计受其启发。
- [JustMCF](https://github.com/XiLaiTL/JustMCF) — 简化 `mcfunction` 工程开发的工具，兼顾原版命令与精简语法。

## Star History

[![Stargazers over time](https://starchart.cc/MinecraftFunctionPlusPlus/MCFPP.svg?variant=adaptive)](https://starchart.cc/MinecraftFunctionPlusPlus/MCFPP)
