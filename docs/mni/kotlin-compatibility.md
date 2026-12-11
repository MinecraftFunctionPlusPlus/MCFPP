# Kotlin/JVM MNI compatibility example

This example builds a Kotlin provider JAR and loads it through the configured jars and injectedBy directive. Every native function takes a NativeCallContext, including top-level functions and static bridges emitted by Kotlin objects and companions.

## Build and run

Use JDK 25. The compiler, standalone provider and generated MNI projects use Kotlin/JVM 2.4.10, matching the Kotlin runtime supplied by the Mcfpm SDK. Both the JVM toolchain and bytecode target are 25. MNI API and DSL design prioritizes Kotlin; Java can call the generated JVM methods.

From the repository root, build the MCFPP runtime JAR first, then the provider JAR:

```powershell
.\gradlew shadowJar
.\gradlew -p examples/kotlin-mni jar
```

If the runtime JAR is elsewhere, pass its path as `-PmcfppApiJar=...` to the second command. The provider build uses that JAR as `compileOnly`; it deliberately does not bundle MCFPP classes or Kotlin runtime classes, which must come from the host compiler's class loader.

Run the sample from its own directory so the relative paths in `mcfpp.toml` and its `jars` entry resolve consistently:

```powershell
Set-Location examples/kotlin-mni
$env:JAVA_HOME = 'C:\path\to\jdk-25'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
java -jar ../../build/libs/MCFPP-0.2.0.jar build --project mcfpp.toml
```

The project source calls `topLevelDouble(21)`, `objectSum<5>(8)`, `objectPing()`, and `objectContextProbe(13)`. MCFPP readonly arguments go in angle brackets before the ordinary argument list, so `objectSum<5>(8)` binds `5` as the readonly `constant` and `8` as the normal `value`. `companionCallerProbe` is registered to show caller ABI metadata; a caller-bearing native is only callable where MCFPP supplies a matching receiver. Output is written under `project/build`.

| MCFPP entry | Kotlin declaration | ABI shape |
|---|---|---|
| `objectPing()` | object `@JvmStatic` | context with no MCFPP arguments |
| `topLevelDouble(value)` | top-level file facade | ordinary argument and published result |
| `objectSum<constant>(value)` | object `@JvmStatic` | read-only plus ordinary argument and published result |
| `companionCallerProbe` | companion `@JvmStatic` | context receiver |
| `objectContextProbe(value)` | object `@JvmStatic` | one `NativeCallContext` parameter |

## Provider ABI rules

The configured class loader loads each named provider class from the configured JAR. Use the exact JVM class name. Kotlin top-level declarations normally live in a generated file-facade class; this sample stabilizes that name with `@file:JvmName("KotlinTopLevelProvider")`. Object and companion members are instance members at the Kotlin language level; `@JvmStatic` emits a static JVM bridge that the current MNI reflection loader can invoke. Registration requires public static methods, so ordinary instance methods and private methods are not provider entries. [Kotlin/JVM static interop](https://kotlinlang.org/docs/java-to-kotlin-interop.html#static-methods).

An `@MNIFunction` is a public static JVM method accepting exactly one `NativeCallContext` parameter and returning JVM `void`. Its annotation declares the MCFPP-visible parameters, receiver, and result type. Read arguments through `context.argument(index)` in readonly-then-normal order and read a member receiver through `context.receiverValue()`. Publish a non-void MCFPP result with `context.publishResult(value)`.

Kotlin default parameter values do not automatically become MCFPP defaults. Java callers see the full Kotlin signature unless the function opts into generated overloads with `@JvmOverloads`; MCFPP registration uses only the explicit `@MNIFunction` metadata and the reflected JVM signature. Likewise, `suspend` functions have coroutine calling semantics and do not match the supported synchronous context ABI; the loader rejects such a signature. [Kotlin default argument interop](https://kotlinlang.org/docs/java-to-kotlin-interop.html#overloads-generation), [Kotlin suspending functions](https://kotlinlang.org/spec/asynchronous-programming-with-coroutines.html).

This runnable example uses the native API. Macro descriptors have a separate registration and expansion path; these examples do not claim that a Kotlin `@MNIMacro` body can be executed as a native function.

## Validation

From the repository root, build the runtime and example provider JAR using the commands above. Then run the compiler from the example directory with `java -jar ../../build/libs/MCFPP-0.2.0.jar build --project mcfpp.toml`. The compiler reads the configured provider JAR and the `.mcfpp` directives, then compiles the sample project. The configured-JAR integration check is `MniConfiguredJarInjectionTest.sourceDirectiveLoadsOnlyConfiguredJarProvidersDiscoversMacrosAndInvokesLegacyMni`.
