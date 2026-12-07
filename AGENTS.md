# MCFPP Compiler Engineering Guidelines

## Architecture & Modularity
- **File size limit**: Keep every file under `src/main` and `mcfpp-library-model/src/main` at `<= 700` lines. Do not grow grandfathered files above their cap in `ArchitectureGuardrailsTest`; decompose cohesive helpers instead.
- **Single grammar source**: Keep ANTLR `.g4` files exclusively under `src/main/antlr/`. Never duplicate grammars in subprojects or sibling repos.
- **Java 21 compatibility for `:mcfpp-syntax`**: `mcfpp-syntax` is consumed by the IntelliJ plugin (JBR 21) and MUST keep `options.release.set(21)` (classfile major version `<= 65`).
- **Thread-local compiler state**: Keep per-compilation state inside `CompilerState` / `CompilationSession`. Never introduce global mutable singletons or reflection-based `*Journal*.kt` state snapshots; keep `forkEvery = 0` parallel tests green.

## Performance Guardrails
- **Avoid `O(N^2)` universe scans**: Never flatten all `localNamespaces + libNamespaces + stdNamespaces` inside per-function lowering, analysis, or backend loops. Scope `PrimitiveBodyPreparation` and IR passes to the reachable call subgraph.
- **No hot-path `Regex(...)` compilation**: Hoist static `Regex` instances to `private val` constants, or use direct character loops in hot encoders/passes.
- **No redundant whole-program passes**: Do not run `OptimizationPipeline.finish()` or full-graph `EffectAnalysis` multiple times per build/function. Preserve in-place `CompilerSavepoint` commits while keeping failure rollback intact.
- **Cache coherence**: Whenever caching scope/lookup views (e.g. `FileScope.accessibleScopes`), invalidate them on mutations AND `CompilerSavepoint` rollbacks.

## MNI Authoring
- Design MNI APIs, macro DSLs, examples, and project templates for Kotlin first. Java interoperability means Java can call the emitted JVM methods; Java authoring convenience is not a design requirement.
- Implement built-in MNI providers and annotations in Kotlin. Preserve the JVM names and static entry points used by MCFPP registration when migrating an existing provider.
- Expose every MNI macro through an explicit MCFPP `func ... = Provider.method` declaration, using the same syntax as native MNI functions. `injectedBy` does not expose macros. Keep annotation signatures as type lists (`normalParams`, `returnType`); infer parameter modes from JVM wrappers.

## Documentation & Verification
- **Keep README human and concise**: Put detailed syntax specs, migration rules, and implementation notes under `docs/`. Do NOT append per-PR changelog paragraphs, retired-syntax notices, or `Future Plans` checklists to `README.md` or `README_CN.md`.
- **Verification**: Never weaken or delete test assertions to make a build pass. Run `ArchitectureGuardrailsTest` alongside targeted tests when adding or editing source files.
- **Local IDEA plugin updates**: Install the built plugin ZIP from PowerShell before interactive verification in the user's regular IntelliJ IDEA profile. Follow the command-line installation steps in `../mcfpp-language-support/AGENTS.md`.
