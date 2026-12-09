---
name: check-pr
description: Inspect, assess, reply to, fix, and resolve GitHub Pull Request review threads and monitor CI status. Use when asked to check PR comments, address PR reviews, or run /check-pr.
---

# PR Review and Resolution

Follow every step in order; do not resolve a thread or claim completion until all
applicable verification checks pass and CI status is inspected.

## Workflow

1. **Track the PR:** If PR-linking tools are available, ensure the PR is linked to
   the current session before and after making updates.
2. **Fetch reviews and unresolved threads:** Query unresolved `reviewThreads`
   (including thread IDs, file paths, lines, and comments) using the GraphQL query
   in [`references/graphql.md`](references/graphql.md).
3. **Assess every comment against the code:** Verify each point against the actual
   implementation, contracts (`AGENTS.md`, `GLOSSARY.md`), and runtime constraints
   before accepting or rejecting it. Classify every item as `Valid`,
   `Partially Valid`, or `Invalid / False Positive` with concrete rationale and
   edge-case analysis (resource cleanup, concurrency, isolation, or schema impact).
4. **Reply on each review thread:** Post a concise technical reply explaining the
   assessment and planned disposition using the reply mutation in
   [`references/graphql.md`](references/graphql.md).
5. **Implement valid fixes:**
   - Follow `src/main/resources/cs1302_checks_extended.xml` (120-char lines,
     60-line methods, explicit types, closing-brace comments, required Javadoc)
     and `AGENTS.md`.
   - Write focused behavioral tests of observable contracts, edge cases, and
     failure modes; do not add coverage-padding tests.
   - Update affected present-tense docs, Javadoc, or CLI reference in the same
     change when behavior changes.
6. **Verify serially:** Run the checks covering the modified paths from the
   repository root:
   - Always for Java/launcher changes: `./mvnw -B -ntp clean package`
   - Capture, serialization, or example changes:
     `./scripts/uv run --locked python -m unittest discover -s examples -p test_verify.py`
     and `./scripts/uv run --locked python examples/verify.py`
   - Python script changes: `./scripts/uv run --locked python scripts/check_pom.py`,
     Ruff check/format, `ty check scripts`, and `scripts/tests`
   - Documentation changes: `./mvnw -B -ntp validate javadoc:javadoc` and
     `./mvnw -B -ntp -Pdocsite verify`
   - Confirm staged content passes `.githooks/pre-commit`.
7. **Commit, push, and resolve:**
   - Commit with Conventional Commits (no unrequested attribution trailers) and push.
   - Resolve addressed review threads via [`references/graphql.md`](references/graphql.md).
   - Post a PR comment referencing the resolving commit SHA and summarizing each
     disposition.
   - Re-request review when appropriate, then monitor `gh pr view <PR> --json statusCheckRollup`
     until required checks (`Regression gates`, `Documentation`) settle.
