# Contributing to cs1302-tracer

Use a full **JDK 21 or 25** and **Git**. The scripts wrapper provisions managed Python
3.15 and the locked development tools. `.java-version` selects JDK 25.
The **Maven** wrapper supplies Maven. Run these commands from the repository root:

```sh
./mvnw -B -ntp package
./scripts/uv run python -m unittest discover -s examples -p test_verify.py
./scripts/uv run python examples/verify.py
```

The `package` phase also builds the Maven CLI launcher and runs its unit and
POM-free integration tests with informational **JaCoCo** coverage reporting. See the
[launcher build](docs/contributing/development.md#maven-cli-launcher).

The normal build runs **Checkstyle**, tests, and informational JaCoCo line/branch
coverage reporting without a minimum percentage threshold. The Java CI matrix runs
the same `./mvnw -B -ntp clean package` build; the `Regression gates` check requires
successful Java, documentation, scripts, and Windows packaging/launcher jobs. See the
[merge gate](docs/contributing/development.md#required-ci-regression-gates).
Local commits run staged whitespace and Java Checkstyle checks; they can precede
the full test suite. Required CI and release preparation retain the full regression
gates. Before running Maven `clean`, preserve any needed audit evidence under
`target/`. Run Java tests, trace fixture verification, and executable documentation
checks serially because they share temporary-directory checks.

- [Development guide](docs/contributing/development.md#everyday-workflow): choose checks for your change, then configure local hooks, coverage, and example regeneration.
- [Architecture](docs/contributing/architecture.md): compilation, tracing, serialization, and lifecycle.
- [Documentation maintenance](docs/contributing/documentation.md): checks, release snapshots, deployment, and retries.

## Python tooling

Run `./scripts/uv sync --locked`, then follow the
[scripts quality commands](scripts/README.md#tests-and-development-tools).
CI enforces **Ruff** lint/format checks, **ty**, and passing Python tests, with
informational line/branch coverage reporting. Tests live under `scripts/tests/`;
subprocess coverage is combined before reporting. The scripts CI job is required
for merges and releases; local Git hooks check staged whitespace and Java style.

## Documentation changes

Build and validate the site with the opt-in Maven profile:

```sh
./mvnw -B -ntp -Pdocsite verify
```

It uses **Maven Site Plugin 3.22.0** and **Supa Maven Skin 0.2.1**, then checks
executable examples, release metadata, **Javadoc**, all retained guide channels,
and rendered links. For a static preview of the complete output:

```sh
./scripts/uv run --locked python scripts/serve_docs.py --port 3100
```

See [documentation builds](docs/contributing/documentation-builds.md) for prerequisites
and published-mode builds, and the [release runbook](docs/contributing/releases.md#release-rehearsal)
for release rehearsal. Python tooling changes also require
the [scripts quality gates](scripts/README.md#tests-and-development-tools).

For CLI changes, regenerate help with `./scripts/uv run python scripts/check_docs.py --update-cli`
and review the diff. Keep README and HACKING concise; detailed guides belong in
`docs/`, which the site renders directly. Review prose when behavior changes even
if automated checks pass.

First-party contributions are covered by the repository's [MIT license](LICENSE).
