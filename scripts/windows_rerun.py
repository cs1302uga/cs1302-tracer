"""Rerun a CI run's failed jobs once when a Windows runner stopped starting processes (#84).

``rerun`` classifies the first attempt of a completed ``CI / Release`` run and asks GitHub
to rerun its failed jobs only when every failure carries the runner-start fingerprint.
``replay`` classifies any run's first attempt and never reruns. Classification is the pure
``classify`` function; the GitHub CLI (``gh``) is the only external boundary.
"""

import argparse
import json
import os
import re
import subprocess
import sys
import time
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from typing import TYPE_CHECKING, Any, cast
from urllib.parse import quote

if TYPE_CHECKING:
    from collections.abc import Callable

type Record = dict[str, Any]

WORKFLOW_PATH = ".github/workflows/build.yml"
WINDOWS_JOB = "Windows packaging and launchers (Java "
GATES_JOB = "Regression gates"
POST_STEPS = ("Post Run actions/checkout@", "Post Run actions/setup-java@")
TEST_STEPS = frozenset(
    {
        "Test Maven launcher without a caller POM",
        "Analyze Windows launchers and test documented JDK selection",
        "Verify Windows launcher distribution",
    }
)
# STATUS_DLL_INIT_FAILED as a signed decimal exit status or as the NTSTATUS hex value.
SIGNATURE = re.compile(r"(?<![0-9])-1073741502(?![0-9])|\b0xC0000142\b", re.IGNORECASE)
BOT = "github-actions[bot]"
WEEKLY_CAP = 8
FOLLOW_INTERVAL = 30.0
FOLLOW_LIMIT = 40 * 60.0
# Before build.yml set fail-fast: false, GitHub cancelled a failed Windows job's matrix
# sibling 4-9 s after the failure ended (all 13 census cases). A cancellation outside this
# window, such as a job stopped at its timeout, is not fail-fast and vetoes a rerun.
FAIL_FAST_WINDOW = timedelta(seconds=30)


@dataclass(frozen=True)
class Decision:
    """Whether to rerun, with one reason per rejected rule or unsuccessful job."""

    rerun: bool
    reasons: tuple[str, ...]


class GhError(RuntimeError):
    """A failed ``gh`` command, with its HTTP status when ``gh`` reported one."""

    def __init__(self, status: int | None, message: str) -> None:
        """Keep the reported HTTP status for callers that tolerate specific refusals."""
        super().__init__(message)
        self.status = status


FAILURES = (GhError, OSError, subprocess.SubprocessError, ValueError, KeyError, TypeError, AttributeError)


def run_rejection(run: Record) -> str | None:
    """Return why a run is ineligible, or ``None`` for a failed first attempt we may rerun."""
    if run["path"] != WORKFLOW_PATH:
        return f"workflow {run['path']} is not {WORKFLOW_PATH}"
    if (run["status"], run["conclusion"]) != ("completed", "failure"):
        return f"run is {run['status']}/{run['conclusion']}, not completed/failure"
    if run["run_attempt"] != 1:
        return f"attempt {run['run_attempt']} is not the first attempt"
    branch, event = run["head_branch"], run["event"]
    if branch.startswith("release/"):
        return f"{branch} is a release branch"
    if run["head_repository"]["full_name"] != run["repository"]["full_name"]:
        return f"head repository {run['head_repository']['full_name']} is a fork"
    if event == "pull_request" or (event == "push" and branch == "main"):
        return None
    return f"{event} of {branch} is neither a pull request nor a push to main"


def is_windows(job: Record, conclusion: str) -> bool:
    """Report whether a job is a Windows matrix job with the given conclusion."""
    return job["name"].startswith(WINDOWS_JOB) and job["conclusion"] == conclusion


def completed_at(job: Record) -> datetime | None:
    """Return when a job completed, or ``None`` when the job does not say."""
    value = job.get("completed_at")
    return datetime.fromisoformat(value) if isinstance(value, str) else None


def fingerprint_verdict(job: Record, log_for: Callable[[int], str]) -> tuple[bool, str]:
    """Return whether a failed Windows job carries the runner-start fingerprint, and why not."""
    failed = [step["name"] for step in job["steps"] if step["conclusion"] == "failure"]
    if not all(any(step.startswith(prefix) for step in failed) for prefix in POST_STEPS):
        return False, "the checkout and setup-java post steps did not both fail"
    others = [step for step in failed if not step.startswith("Post Run ")]
    if len(others) > 1 or not TEST_STEPS.issuperset(others):
        return False, f"unexpected failed steps: {', '.join(others)}"
    if not SIGNATURE.search(log_for(job["id"])):
        return False, "log lacks -1073741502 or 0xC0000142"
    return True, "runner-start fingerprint matched"


def cancelled_verdict(job: Record, matched: list[datetime]) -> tuple[bool, str]:
    """Tolerate a cancelled Windows job only as fail-fast fallout of a fingerprinted sibling."""
    end = completed_at(job)
    if end is not None and any(timedelta(0) <= end - failed <= FAIL_FAST_WINDOW for failed in matched):
        return True, "cancelled by fail-fast within 30 s after a fingerprinted sibling failed"
    return False, "cancelled, but not within 30 s after a fingerprinted Windows failure"


def classify(run: Record, jobs: list[Record], log_for: Callable[[int], str]) -> Decision:
    """Decide from a run and its first-attempt jobs; ``log_for`` is called only for candidates."""
    rejection = run_rejection(run)
    if rejection is not None:
        return Decision(False, (rejection,))
    unsuccessful = [job for job in jobs if job["conclusion"] not in ("success", "skipped")]
    fingerprints = [fingerprint_verdict(job, log_for) if is_windows(job, "failure") else None for job in unsuccessful]
    matched = [job for job, verdict in zip(unsuccessful, fingerprints, strict=True) if verdict and verdict[0]]
    ends = [end for end in map(completed_at, matched) if end is not None]
    reasons: list[str] = []
    allowed = True
    for job, fingerprint in zip(unsuccessful, fingerprints, strict=True):
        if fingerprint is not None:
            ok, reason = fingerprint
        elif job["name"] == GATES_JOB and job["conclusion"] == "failure":
            ok, reason = True, "aggregate of the other jobs"
        elif is_windows(job, "cancelled"):
            ok, reason = cancelled_verdict(job, ends)
        else:
            ok, reason = False, f"{job['conclusion']} vetoes a rerun"
        reasons.append(f"{job['name']} ({job['conclusion']}): {reason}")
        allowed = allowed and ok
    if not matched:
        reasons.append("no Windows job matched the runner-start fingerprint")
    return Decision(allowed and bool(matched), tuple(reasons))


def gh(*arguments: str) -> str:
    """Run ``gh`` and return its output, raising ``GhError`` with any reported HTTP status."""
    result = subprocess.run(["gh", *arguments], capture_output=True, text=True, timeout=120, check=False)
    if result.returncode:
        status = re.search(r"\(HTTP (\d{3})\)", result.stderr)
        message = result.stderr.strip() or f"gh exited with status {result.returncode}"
        raise GhError(int(status[1]) if status else None, message)
    return result.stdout


def gh_json(path: str) -> Record:
    """Read one JSON object from the GitHub REST API."""
    value = json.loads(gh("api", path))
    if not isinstance(value, dict):
        raise TypeError(f"{path} did not return a JSON object")
    return cast("Record", value)


def first_attempt_jobs(repo: str, run_id: int) -> list[Record]:
    """Read every job of a run's first attempt, rejecting a partial listing."""
    page = gh_json(f"repos/{repo}/actions/runs/{run_id}/attempts/1/jobs?per_page=100")
    jobs = cast("list[Record]", page["jobs"])
    if len(jobs) != page["total_count"]:
        raise ValueError(f"run {run_id} listed {len(jobs)} of {page['total_count']} jobs")
    return jobs


def bot_reruns(repo: str, now: datetime) -> int:
    """Count CI runs created in the last seven days whose latest attempt the bot started.

    A run without a reported triggering actor is not counted.
    """
    since = quote(">=" + (now - timedelta(days=7)).strftime("%Y-%m-%dT%H:%M:%SZ"))
    output = gh(
        "api",
        "--paginate",
        f"repos/{repo}/actions/workflows/build.yml/runs?per_page=100&created={since}",
        "--jq",
        ".workflow_runs[]",
    )
    runs = [cast("Record", json.loads(line)) for line in output.splitlines() if line.strip()]
    return sum(1 for run in runs if run["run_attempt"] > 1 and (run.get("triggering_actor") or {}).get("login") == BOT)


def follow(repo: str, run_id: int, clock: Callable[[], float], sleep: Callable[[float], None]) -> tuple[str, str]:
    """Wait for attempt 2 of a main push; deploy documentation if it succeeds."""
    deadline = clock() + FOLLOW_LIMIT
    while True:
        run = gh_json(f"repos/{repo}/actions/runs/{run_id}")
        if run["run_attempt"] >= 2 and run["status"] == "completed":
            if run["conclusion"] == "success":
                gh("workflow", "run", "docs-deploy.yml", "--ref", "main", "--repo", repo)
                return "notice", f"Attempt {run['run_attempt']} succeeded; dispatched docs-deploy.yml on main."
            return "notice", f"Attempt {run['run_attempt']} concluded {run['conclusion']}; documentation not deployed."
        if clock() >= deadline:
            return "error", "Attempt 2 did not finish in 40 minutes; if it succeeds, dispatch docs-deploy.yml on main."
        sleep(FOLLOW_INTERVAL)


def report(level: str, message: str, reasons: tuple[str, ...] = ()) -> None:
    """Emit a workflow annotation and append the message and reasons to the step summary."""
    escaped = message.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
    print(f"::{level} title=Windows runner rerun::{escaped}")
    for reason in reasons:
        print(f"  {reason}")
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a", encoding="utf-8") as stream:
            stream.write(f"**{level}:** {message}\n\n" + "".join(f"- {reason}\n" for reason in reasons) + "\n")


def execute(
    command: str, repo: str, run_id: int, clock: Callable[[], float], sleep: Callable[[float], None], now: datetime
) -> int:
    """Classify a run and, for ``rerun``, request and follow at most one rerun."""
    base = f"repos/{repo}/actions/runs/{run_id}"
    run = gh_json(base if command == "rerun" else f"{base}/attempts/1")
    # Job logs contain ANSI colour codes, which gh refuses to print without this flag.
    decision = classify(
        run,
        first_attempt_jobs(repo, run_id),
        lambda job: gh("api", "--allow-escape-sequences", f"repos/{repo}/actions/jobs/{job}/logs"),
    )
    verdict = "eligible for" if decision.rerun else "not eligible for"
    if command == "replay" or not decision.rerun:
        prefix = "Replay: " if command == "replay" else ""
        report("notice", f"{prefix}run {run_id} is {verdict} an automatic rerun.", decision.reasons)
        return 0
    count = bot_reruns(repo, now)
    if count >= WEEKLY_CAP:
        report("error", f"Run {run_id} not rerun: {count} bot reruns in 7 days reached the cap of {WEEKLY_CAP}.")
        return 1
    latest = gh_json(base)
    if (latest["run_attempt"], latest["status"]) != (1, "completed"):
        report("notice", f"Run {run_id} not rerun: it is now attempt {latest['run_attempt']} ({latest['status']}).")
        return 0
    try:
        gh("api", "--method", "POST", f"{base}/rerun-failed-jobs")
    except GhError as error:
        if error.status not in (403, 409):
            raise
        report("notice", f"Run {run_id} not rerun: GitHub refused (HTTP {error.status}).")
        return 0
    report("notice", f"Requested a rerun of run {run_id}'s failed jobs.", decision.reasons)
    if run["event"] != "push":
        return 0
    try:
        level, message = follow(repo, run_id, clock, sleep)
    except FAILURES as error:
        level = "error"
        message = (
            f"Requested the rerun, but following attempt 2 failed: {error}. "
            "If attempt 2 succeeds, dispatch docs-deploy.yml on main."
        )
    report(level, message)
    return 1 if level == "error" else 0


def main(
    argv: list[str] | None = None,
    *,
    clock: Callable[[], float] = time.monotonic,
    sleep: Callable[[float], None] = time.sleep,
    now: datetime | None = None,
) -> int:
    """Run the CLI; an API, transport or data error exits 1, and before the request it prevents a rerun.

    An error while following attempt 2 is reported as such, because the rerun was already requested.
    """
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("rerun", "replay"))
    parser.add_argument("--repo", required=True, help="owner/name of the repository")
    parser.add_argument("--run", required=True, type=int, help="CI / Release workflow run ID")
    args = parser.parse_args(argv)
    try:
        return execute(args.command, args.repo, args.run, clock, sleep, now or datetime.now(UTC))
    except FAILURES as error:
        report("error", f"Windows rerun check for run {args.run} failed: {error}")
        return 1


if __name__ == "__main__":
    sys.exit(main())
