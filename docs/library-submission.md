# Submit a library for review

Set the final package identity and the license in `mcfpp.toml`:

```toml
[library]
coordinate = "io.github.example:score-utils"
version = "1.0.0"

[publish]
license = "MIT"
```

Use the actual license. The existing top-level `version` is still the
Minecraft target. No separate Mcfpm project is needed. The Git working tree
must be clean and HEAD must exist in the public source repository. The CLI
uses the GitHub `origin` or the optional `publish.source-repo = "owner/repo"`.

- `mcfpp submit --dry-run` writes two review artifacts under
  `.mcfpp/submission/`. It does not upload or create an issue. Add `--offline`
  when all build dependencies are cached.
- `mcfpp submit` uses authenticated `gh` to create or reuse the source
  Release, checks its exact commit and asset digests and opens (or prints)
  a prefilled Mcfpm Issue Form. Verify the form and click Submit.
- `mcfpp submit --create-issue` creates the same issue using `gh`, if that
  login can open issues in the destination repository. Do not use a
  source-repository-only automation token for cross-repo posting.

The default tag is `v<library.version>`; `[publish.github]` can override
`release-tag` or `issue-repo`. Retry with identical bytes rather than
overwriting assets. For changed bytes increment the library version.
Compilation only pins dependencies whose exact identities are embedded in
the library; authored requirements and lockfiles are not rewritten.
Submission does not publish to Maven Central or approve the Issue.

Gradle compilation runs only for MNI-enabled projects. This non-executable
review path cannot distribute exported native bindings or JVM plugin
artifacts. These need separate signing and explicit consumer trust.

For an isolated Unix fixture using a built candidate CLI, run
`python3 examples/submission/run.py /path/to/approve-mcfpp-library.py /path/to/mcfpp`.
It replaces only the GitHub transport and admin lookup with fixtures; the
compiler, descriptor, ZIP, audit, Maven-layout repository, dependency install
and clean consumer build are real. Use an isolated compiler user home when
running it to avoid polluting normal package caches.
