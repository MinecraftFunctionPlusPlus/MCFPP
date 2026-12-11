<picture>
  <source media="(prefers-color-scheme: dark)" srcset="./docs/assets/mcfpp-banner-dark.svg">
  <source media="(prefers-color-scheme: light)" srcset="./docs/assets/mcfpp-banner-light.svg">
  <img alt="MCFPP" src="./docs/assets/mcfpp-banner-light.svg" width="560">
</picture>

**A statically typed, object-oriented programming language that compiles to vanilla Minecraft data packs.**

[简体中文](./README_CN.md) · [Documentation](https://www.mcfpp.top) · [Release Notes](./RELEASE-NOTES.md) · [IDE Support](https://github.com/Alumopper/mcfpp-language-support)

---

Writing a handful of `.mcfunction` commands is straightforward, until your gameplay logic grows into nested conditions, loops, math formulas, and shared data structures—at which point half your time goes into managing temporary scoreboards, storage paths, and split files.

MCFPP lets you write data packs with familiar C-like syntax—variables, functions, generics, `data` templates, and inline Minecraft commands—and handles scoreboard allocation, control flow lowering, and command optimization when building a standard data pack.

> MCFPP is currently at **0.2.0** (early development). Language details and standard library APIs are still evolving.

## A Quick Look

### Functions, Control Flow, and Inline Commands

Write normal expressions and branches right alongside vanilla commands. Lines starting with `/` run as raw Minecraft commands, and `/{ ... }` opens a command block where `${expr}` interpolates values and `/...` drops back into MCFPP statements:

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

### Data Templates, Properties, and Generics

Encapsulate state and behavior with `data` templates, custom getters/setters, constructors, and compile-time generics (`<T>` for types, `<N: int>` for readonly values). Use `abstract data` for shared contracts and `///` for Markdown doc comments exported by `mcfpp doc`:

```mcfpp
/// # Box
/// A typed container with custom property accessors.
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

### Targeting Specific Minecraft Versions

Set `version` in `mcfpp.toml` (for example, `version = "26.3"`). Builds targeting `26.3` automatically use native number providers and NBT floats instead of the legacy math library, and `#if` directives let one codebase support multiple versions:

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

## Quick Start

1. **Install JDK 25+** and extract the `mcfpp-0.2.0` archive (`zip` on Windows, `tar.xz` on Linux/macOS). Set `JAVA_HOME` and add the extracted `bin` directory to your `PATH`, then verify with `mcfpp --version`. Detailed steps are in [INSTALL.md](./INSTALL.md).
2. **Create and build a project:**

```sh
mcfpp init hello
cd hello
mcfpp build
```

A few other useful commands:
- `mcfpp init hello --mni` — scaffold a project with Kotlin MNI macros and Kotlin tests
- `mcfpp doc` — export offline HTML and JSON API docs from `///` comments (see [docs/documentation.md](./docs/documentation.md))
- Editor integration (IntelliJ IDEA plugin & VS Code / LSP) lives in [mcfpp-language-support](https://github.com/Alumopper/mcfpp-language-support)

## Documentation

- [MCFPP Website & API Reference](https://www.mcfpp.top)
- [CLI & Project Layout (`mcfpp.toml` / `mcfpp-packages.json`)](./docs/cli.md)
- [Standard Library Guide](./docs/standard-library.md)
- [Type System Specification](./docs/type-system/specification.md) & [Migration Guide](./docs/type-system/migration.md)
- [ScoreRef & NBTRef Reference Values](./docs/type-system/reference-values.md)
- [Kotlin MNI Macros & Native Interop](./docs/mni/README.md)
- [Prebuilt Libraries & Compiler Bridge](./examples/libraries/README.md) · [Bridge API](./docs/library/compiler-bridge.md)
- [26.3 Float Providers Backend](./docs/float-providers-26.3.md)
- [Compiler Architecture Guide (中文)](./docs/compiler-architecture.md)

## Building from Source

Requires **JDK 25+** and the Mcfpm SDK setup described in [docs/cli.md](./docs/cli.md).

```sh
# Fast local packaging (skips release compression)
./gradlew shadowJar
./gradlew installShadowDist

# Full size-optimized release archive -> build/releases/0.2.0
./gradlew release
```

On Windows, replace `./gradlew` with `.\gradlew.bat`.

## Related Projects

- [MCSharp](https://github.com/Voziv/MCSharp) — A C# data pack library (now discontinued) that inspired several early ideas in MCFPP.
- [JustMCF](https://github.com/XiLaiTL/JustMCF) — A streamlined `mcfunction` project tool combining vanilla commands with concise shorthand syntax.
