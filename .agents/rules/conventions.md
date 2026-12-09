---
trigger: always_on
---

# Repository Conventions

Authoritative build, testing, documentation, and release rules live in `AGENTS.md`,
`scripts/AGENTS.md`, `pom.xml`, and `src/main/resources/cs1302_checks_extended.xml`.
This file records only unwritten conventions and library gotchas not captured there.

## Commit messages

Use a Conventional Commits subject line (`feat:`, `fix:`, `docs:`, `refactor:`,
`test:`, `chore:`). When a change spans multiple areas, add concise body bullets
grouped by impact (for example, functional changes, docs/examples, and verification).
Do not add manual version-bump bullets or unrequested attribution trailers; signed
releases use `scripts/release.py`.

## Picocli default-true boolean options

In Picocli 4.7.7, avoid `@Option(names = "--<flag>", negatable = true)` on booleans
that default to `true`, because `--no-<flag>` may fail to toggle them to `false`.
Define explicit `--<flag>` and `--no-<flag>` setter methods instead (see
`setEvalEnumHash` / `setNoEvalEnumHash` in
`src/main/java/cs1302/tracer/internal/execution/JobOptions.java`).

## Reference examples (`examples/exampleN/`)

When adding a new reference example:

1. Place source files under `examples/exampleN/` in a package matching the topic.
2. Add an executable `test.sh` delegating to `../test.sh` and a `README.md`
   describing the example; keep generated `*.json` files gitignored.
3. Update the example count in `docs/contributing/development.md#running-example-traces`.
4. Verify with `./examples/generate_all.sh` and `./scripts/uv run --locked python examples/verify.py`.
