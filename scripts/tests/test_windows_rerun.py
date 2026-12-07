"""Exercise the Windows runner-start rerun classifier and its GitHub CLI boundary."""

import contextlib
import copy
import io
import json
import os
import re
import subprocess
import sys
import tempfile
import unittest
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import TYPE_CHECKING, Any
from unittest import mock

import windows_rerun
from tests.support import SCRIPTS, executable

if TYPE_CHECKING:
    from collections.abc import Callable

type Case = dict[str, Any]

# Reduced from the #84 census of all 402 Windows executions: only unsuccessful jobs keep
# their unsuccessful steps, and each log is the matching excerpt.
CASES: list[Case] = json.loads((Path(__file__).parent / "windows_rerun_cases.json").read_text())
REPO = "cs1302uga/cs1302-tracer"
BASE = next(case for case in CASES if case["name"] == "confirmed LauncherIT 146077765313")
WINDOWS_ID = 146077765313
RUN_ID = BASE["run"]["id"]
RUN = f"GET repos/{REPO}/actions/runs/{RUN_ID}"
JOBS = f"{RUN}/attempts/1/jobs"
POST = f"POST repos/{REPO}/actions/runs/{RUN_ID}/rerun-failed-jobs"
LISTING = f"GET repos/{REPO}/actions/workflows/build.yml/runs"
LOG = f"GET repos/{REPO}/actions/jobs/{WINDOWS_ID}/logs"

# The fake gh answers by method and query-free path, consuming one response per call and
# repeating the last one; it records each argument list beside its state file.
FAKE_GH = r"""
import json, os, sys
path = os.environ['FAKE_GH']
state = json.load(open(path))
args = sys.argv[1:]
with open(path + '.calls', 'a') as stream:
    stream.write(json.dumps(args) + '\n')
if args[0] == 'api':
    method = args[args.index('--method') + 1] if '--method' in args else 'GET'
    key = method + ' ' + next(arg for arg in args if arg.startswith('repos/')).split('?')[0]
else:
    key = ' '.join(args[:2])
responses = state['responses'].get(key)
if responses is None:
    sys.stderr.write('gh: Not Found (HTTP 404)\n')
    sys.exit(1)
index = state['counts'].get(key, 0)
state['counts'][key] = index + 1
json.dump(state, open(path, 'w'))
response = responses[min(index, len(responses) - 1)]
if '\x1b' in response.get('stdout', '') and '--allow-escape-sequences' not in args:
    # Real gh refuses to print a response with terminal escape sequences without this flag.
    sys.stderr.write('the response contains terminal escape sequences; '
                     'pass --allow-escape-sequences to output it anyway\n')
    sys.exit(1)
sys.stdout.write(response.get('stdout', ''))
sys.stderr.write(response.get('stderr', ''))
sys.exit(response.get('code', 0))
"""


def windows(case: Case) -> Case:
    """Return the fingerprinted Windows job of a case derived from BASE."""
    return next(job for job in case["jobs"] if job.get("id") == WINDOWS_ID)


def conclude(case: Case, name: str, conclusion: str) -> None:
    """Change one named job's conclusion."""
    next(job for job in case["jobs"] if job["name"] == name)["conclusion"] = conclusion


def without_setup_java(case: Case) -> None:
    """Let the setup-java post step succeed."""
    windows(case)["steps"] = [step for step in windows(case)["steps"] if "setup-java" not in step["name"]]


def bootstrap_failure(case: Case) -> None:
    """Replace the failed test step with a failed bootstrap step."""
    steps = windows(case)["steps"]
    steps[0] = {"name": "Bootstrap wrapper and package", "conclusion": "failure"}


def cancel_after(seconds: float | None) -> Callable[[Case], None]:
    """Move the cancelled Windows sibling's completion relative to the fingerprinted failure."""

    def mutate(case: Case) -> None:
        sibling = next(job for job in case["jobs"] if job["conclusion"] == "cancelled")
        if seconds is None:
            del sibling["completed_at"]
            return
        failed = datetime.fromisoformat(windows(case)["completed_at"])
        sibling["completed_at"] = (failed + timedelta(seconds=seconds)).isoformat()

    return mutate


def gates_only(case: Case) -> None:
    """Leave only the aggregate gate failed."""
    windows(case).update(conclusion="success", steps=[])
    conclude(case, "Windows packaging and launchers (Java 25)", "success")


VARIANTS: list[tuple[str, bool, str, Callable[[Case], None]]] = [
    ("tag push", False, "push of v4.4.1 is neither", lambda c: c["run"].update(event="push", head_branch="v4.4.1")),
    (
        "release push",
        False,
        "release/4.5.0 is a release branch",
        lambda c: c["run"].update(head_branch="release/4.5.0"),
    ),
    (
        "other branch push",
        False,
        "push of topic is neither",
        lambda c: c["run"].update(event="push", head_branch="topic"),
    ),
    ("schedule", False, "schedule of main is neither", lambda c: c["run"].update(event="schedule", head_branch="main")),
    ("fork pull request", False, "is a fork", lambda c: c["run"]["head_repository"].update(full_name="fork/tracer")),
    ("attempt 2", False, "attempt 2 is not the first attempt", lambda c: c["run"].update(run_attempt=2)),
    ("other workflow", False, "is not .github/workflows/build.yml", lambda c: c["run"].update(path="x.yml")),
    ("successful run", False, "completed/success, not", lambda c: c["run"].update(conclusion="success")),
    ("running run", False, "in_progress/None, not", lambda c: c["run"].update(status="in_progress", conclusion=None)),
    ("main push", True, "fingerprint matched", lambda c: c["run"].update(event="push", head_branch="main")),
    (
        "cancelled non-Windows job",
        False,
        "Java (ubuntu-latest, 21) (cancelled): cancelled vetoes",
        lambda c: conclude(c, "Java (ubuntu-latest, 21)", "cancelled"),
    ),
    (
        "non-Windows failure",
        False,
        "Java (macos-latest, 25) (failure): failure vetoes",
        lambda c: conclude(c, "Java (macos-latest, 25)", "failure"),
    ),
    (
        "cancelled gate",
        False,
        "Regression gates (cancelled): cancelled vetoes",
        lambda c: conclude(c, "Regression gates", "cancelled"),
    ),
    ("timed-out Windows job", False, "timed_out vetoes", lambda c: windows(c).update(conclusion="timed_out")),
    ("sibling cancelled at the window's end", True, "cancelled by fail-fast within 30 s", cancel_after(30)),
    ("sibling stopped at its timeout", False, "cancelled, but not within 30 s", cancel_after(15 * 60)),
    ("sibling cancelled after 31 s", False, "cancelled, but not within 30 s", cancel_after(31)),
    ("sibling cancelled before the failure", False, "cancelled, but not within 30 s", cancel_after(-1)),
    ("sibling without a completion time", False, "cancelled, but not within 30 s", cancel_after(None)),
    (
        "failure without a completion time",
        False,
        "cancelled, but not within 30 s",
        lambda c: windows(c).pop("completed_at"),
    ),
    (
        "Windows sibling cancelled without a fingerprinted failure",
        False,
        "Windows packaging and launchers (Java 25) (cancelled): cancelled, but not within 30 s",
        without_setup_java,
    ),
    ("only one post step failed", False, "did not both fail", without_setup_java),
    (
        "two failed steps",
        False,
        "unexpected failed steps: Test Maven launcher without a caller POM, Verify Windows launcher distribution",
        lambda c: windows(c)["steps"].append({"name": "Verify Windows launcher distribution", "conclusion": "failure"}),
    ),
    ("Bootstrap failure", False, "unexpected failed steps: Bootstrap wrapper and package", bootstrap_failure),
    ("Regression gates failure alone", False, "no Windows job matched", gates_only),
]
BOUNDARIES = [
    ("expected: <0> but was: <-10737415020>", False),
    ("exit 1-1073741502", False),
    ("status 1073741502", False),
    ("code 0xC00001420", False),
    ("code x0xC0000142", False),
    ("code 0xC0000142a", False),
    ("Cannot start maven from wrapper", False),
    ("STATUS 0XC0000142 in upper case", True),
    ("(exit -1073741502).", True),
    ("-1073741502", True),
]


def decide(case: Case) -> windows_rerun.Decision:
    """Classify a case; an unexpected log request fails with KeyError."""
    return windows_rerun.classify(case["run"], case["jobs"], lambda job: case["logs"][str(job)])


class ClassifyTests(unittest.TestCase):
    """Apply the run, job and fingerprint rules to census cases and targeted variants."""

    def test_census_cases(self) -> None:
        """Select the confirmed runner-start failures and reject every other kind of failure."""
        self.assertEqual(sum(case["expect"] for case in CASES), 8)
        for case in CASES:
            with self.subTest(case["name"]):
                decision = decide(case)
                self.assertEqual(decision.rerun, case["expect"], decision.reasons)
                self.assertIn(case["reason"], "\n".join(decision.reasons))

    def test_variants(self) -> None:
        """Reject tags, release branches, forks, later attempts and any unexplained failure."""
        for name, expected, reason, mutate in VARIANTS:
            with self.subTest(name):
                case = copy.deepcopy(BASE)
                mutate(case)
                decision = decide(case)
                self.assertEqual(decision.rerun, expected, decision.reasons)
                self.assertIn(reason, "\n".join(decision.reasons))

    def test_signature_boundaries(self) -> None:
        """Match the status only as a whole number or hex word, in any letter case."""
        for text, expected in BOUNDARIES:
            with self.subTest(text):
                case = copy.deepcopy(BASE)
                case["logs"] = {str(WINDOWS_ID): text}
                self.assertEqual(decide(case).rerun, expected)

    def test_logs_only_for_candidates(self) -> None:
        """Fetch no log for a rejected run or for a job without both failed post steps."""
        requested: list[int] = []
        case = copy.deepcopy(BASE)
        case["run"]["run_attempt"] = 2
        windows_rerun.classify(case["run"], case["jobs"], lambda job: requested.append(job) or "")
        without_setup_java(case)
        case["run"]["run_attempt"] = 1
        windows_rerun.classify(case["run"], case["jobs"], lambda job: requested.append(job) or "")
        self.assertEqual(requested, [])


class WorkflowDriftTests(unittest.TestCase):
    """Keep the classifier's names in step with the workflows it reads and serves."""

    def test_build_workflow(self) -> None:
        """Match the CI workflow name, Windows job, its actions, test steps and fail-fast."""
        text = (SCRIPTS.parent / windows_rerun.WORKFLOW_PATH).read_text()
        self.assertEqual(text.splitlines()[0], "name: CI / Release")
        job = re.search(r"^  windows-wrapper:\n(.*?)(?=^  \S)", text, re.M | re.S)
        assert job is not None
        block = job[1]
        name = re.search(r"^    name: (.+)$", block, re.M)
        assert name is not None
        self.assertTrue(name[1].startswith(windows_rerun.WINDOWS_JOB), name[1])
        self.assertRegex(block, r"(?m)^    strategy:\n(?:      #.*\n)*      fail-fast: false$")
        uses = re.findall(r"^      - uses: (\S+@)", block, re.M)
        self.assertEqual(["Post Run " + action for action in uses[:2]], list(windows_rerun.POST_STEPS))
        # A name on either step would rename its post step to "Post <name>".
        for action in ("checkout", "setup-java"):
            with self.subTest(action):
                step = re.search(rf"^      - uses: actions/{action}@.*\n(?:(?!      - ).*\n)*", block, re.M)
                assert step is not None
                self.assertNotRegex(step[0], r"(?m)^        name:")
        steps = set(re.findall(r"^      - name: (.+)$", block, re.M))
        self.assertLessEqual(windows_rerun.TEST_STEPS, steps)
        self.assertIn("-1073741502", block)
        self.assertRegex(text, r"(?m)^  regression-gates:\n    name: Regression gates$")

    def test_rerun_workflow(self) -> None:
        """Trigger on CI completion and run main's classifier without persisted credentials."""
        text = (SCRIPTS.parent / ".github/workflows/windows-runner-rerun.yml").read_text()
        self.assertIn("workflows: ['CI / Release']", text)
        self.assertRegex(text, r"ref: main\n\s+persist-credentials: false")
        self.assertIn("scripts/windows_rerun.py rerun", text)
        self.assertIn("scripts/windows_rerun.py replay", text)
        replay = re.search(r"^  replay:\n(.*)", text, re.M | re.S)
        assert replay is not None
        self.assertIn("    permissions:\n      actions: read\n", replay[1])
        self.assertNotIn("actions: write", replay[1])


class CommandLineTests(unittest.TestCase):
    """Run the CLI against a fake gh on PATH; only that external process is substituted."""

    def setUp(self) -> None:
        """Create a fake gh, its state file and a step summary in a temporary directory."""
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        root = Path(temporary.name)
        (root / "bin").mkdir()
        executable(root / "bin/gh", FAKE_GH)
        self.state = root / "gh.json"
        self.recorded = root / "gh.json.calls"
        self.summary = root / "summary.md"
        self.environment = dict(
            os.environ,
            PATH=f"{root / 'bin'}{os.pathsep}{os.environ['PATH']}",
            FAKE_GH=str(self.state),
            GITHUB_STEP_SUMMARY=str(self.summary),
        )

    def serve(self, case: Case, overrides: dict[str, list[dict[str, Any]]] | None = None) -> None:
        """Serve a BASE-derived case's run, jobs and log, replacing any overridden responses."""
        self.recorded.unlink(missing_ok=True)
        responses: dict[str, list[dict[str, Any]]] = {
            RUN: [{"stdout": json.dumps(case["run"])}],
            f"{RUN}/attempts/1": [{"stdout": json.dumps(case["run"])}],
            JOBS: [{"stdout": json.dumps({"total_count": len(case["jobs"]), "jobs": case["jobs"]})}],
            LISTING: [{"stdout": ""}],
            POST: [{"stdout": ""}],
            # Job logs carry ANSI colour codes, as GitHub's step headers do.
            LOG: [{"stdout": "\x1b[36;1m" + case["logs"][str(WINDOWS_ID)]}],
            "workflow run": [{"stdout": ""}],
        }
        self.state.write_text(json.dumps({"responses": responses | (overrides or {}), "counts": {}}))

    def cli(self, command: str) -> subprocess.CompletedProcess[str]:
        """Run the script as the workflow does."""
        return subprocess.run(
            [sys.executable, str(SCRIPTS / "windows_rerun.py"), command, "--repo", REPO, "--run", str(RUN_ID)],
            env=self.environment,
            capture_output=True,
            text=True,
            check=False,
            timeout=60,
        )

    def calls(self) -> list[list[str]]:
        """Return every recorded gh argument list."""
        if not self.recorded.exists():
            return []
        return [json.loads(line) for line in self.recorded.read_text().splitlines()]

    def posted(self) -> bool:
        """Report whether any rerun was requested."""
        return any("POST" in call for call in self.calls())

    def test_replay_never_reruns(self) -> None:
        """Classify the first attempt of a run that a later attempt fixed, and only report it."""
        case = copy.deepcopy(BASE)
        later = dict(case["run"], run_attempt=2, conclusion="success")
        self.serve(case, {RUN: [{"stdout": json.dumps(later)}]})
        result = self.cli("replay")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn(f"::notice title=Windows runner rerun::Replay: run {RUN_ID} is eligible", result.stdout)
        self.assertFalse(self.posted())
        self.assertIn(f"repos/{REPO}/actions/runs/{RUN_ID}/attempts/1", [call[1] for call in self.calls()])
        self.assertIn("runner-start fingerprint matched", self.summary.read_text())

    def test_pull_request_rerun_and_summary(self) -> None:
        """Re-check the run, request one rerun, and write the decision and reasons."""
        self.serve(copy.deepcopy(BASE))
        result = self.cli("rerun")
        self.assertEqual(result.returncode, 0, result.stderr)
        posts = [call for call in self.calls() if "POST" in call]
        self.assertEqual(posts, [["api", "--method", "POST", f"repos/{REPO}/actions/runs/{RUN_ID}/rerun-failed-jobs"]])
        cap = next(call for call in self.calls() if "--paginate" in call)
        self.assertIn("created=%3E%3D", cap[2])
        summary = self.summary.read_text()
        self.assertIn(f"**notice:** Requested a rerun of run {RUN_ID}'s failed jobs.", summary)
        self.assertIn(
            "- Windows packaging and launchers (Java 21) (failure): runner-start fingerprint matched", summary
        )
        self.assertFalse(any(call[0] == "workflow" for call in self.calls()))

    def test_ineligible_run_is_reported(self) -> None:
        """Report an ineligible run without counting reruns or requesting one."""
        case = copy.deepcopy(BASE)
        without_setup_java(case)
        self.serve(case)
        result = self.cli("rerun")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn(f"run {RUN_ID} is not eligible", result.stdout)
        self.assertEqual(
            [call[1] for call in self.calls()][-1], f"repos/{REPO}/actions/runs/{RUN_ID}/attempts/1/jobs?per_page=100"
        )

    def test_second_attempt_on_recheck_skips(self) -> None:
        """Skip when someone started attempt 2 between classification and the request."""
        case = copy.deepcopy(BASE)
        later = dict(case["run"], run_attempt=2, status="in_progress")
        self.serve(case, {RUN: [{"stdout": json.dumps(case["run"])}, {"stdout": json.dumps(later)}]})
        result = self.cli("rerun")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("not rerun: it is now attempt 2 (in_progress)", result.stdout)
        self.assertFalse(self.posted())

    def test_refusals_skip(self) -> None:
        """Treat HTTP 403 and 409 from the rerun request as a reported skip."""
        for status in (403, 409):
            with self.subTest(status=status):
                post = [{"stderr": f"gh: Refused (HTTP {status})\n", "code": 1}]
                self.serve(copy.deepcopy(BASE), {POST: post})
                result = self.cli("rerun")
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertIn(f"GitHub refused (HTTP {status})", result.stdout)

    def test_failures_close_without_rerun(self) -> None:
        """Exit 1 without a rerun for malformed, partial or failed API responses."""
        jobs = {"total_count": 99, "jobs": []}
        cases = {
            "malformed run": ({RUN: [{"stdout": "{not json"}]}, "failed: Expecting property name"),
            "non-object run": ({RUN: [{"stdout": "[]"}]}, "did not return a JSON object"),
            "partial jobs": ({JOBS: [{"stdout": json.dumps(jobs)}]}, "listed 0 of 99 jobs"),
            "silent log failure": ({LOG: [{"code": 2}]}, "gh exited with status 2"),
            "server error": ({POST: [{"stderr": "gh: Boom (HTTP 502)\n", "code": 1}]}, "(HTTP 502)"),
        }
        for name, (overrides, message) in cases.items():
            with self.subTest(name):
                self.serve(copy.deepcopy(BASE), overrides)
                result = self.cli("rerun")
                self.assertEqual(result.returncode, 1, result.stdout)
                self.assertIn("::error title=Windows runner rerun::", result.stdout)
                self.assertIn(message, result.stdout)
                if name != "server error":
                    self.assertFalse(self.posted())

    def test_weekly_cap(self) -> None:
        """Count only bot-started later attempts and stop loudly at the cap."""
        bot = {"run_attempt": 2, "triggering_actor": {"login": "github-actions[bot]"}}
        others = [
            dict(bot, run_attempt=1),
            dict(bot, triggering_actor={"login": "maintainer"}),
            dict(bot, triggering_actor=None),
            {"run_attempt": 3},
        ]
        for count, code in ((7, 0), (8, 1)):
            with self.subTest(count=count):
                listing = "\n".join(json.dumps(run) for run in [bot] * count + others) + "\n\n"
                self.serve(copy.deepcopy(BASE), {LISTING: [{"stdout": listing}]})
                result = self.cli("rerun")
                self.assertEqual(result.returncode, code, result.stdout)
                self.assertEqual(self.posted(), code == 0)
                if code:
                    self.assertIn("::error title=Windows runner rerun::", result.stdout)
                    self.assertIn("8 bot reruns in 7 days reached the cap of 8", result.stdout)

    def follow(
        self, attempts: list[dict[str, Any]], *, summary: bool = True, error: bool = False
    ) -> tuple[int, list[float]]:
        """Rerun a main push in process with a fake clock, serving later attempts and then any error."""
        case = copy.deepcopy(BASE)
        case["run"].update(event="push", head_branch="main")
        first = {"stdout": json.dumps(case["run"])}
        later = [{"stdout": json.dumps(dict(case["run"], **a))} for a in attempts]
        failure = [{"stderr": "gh: Bad gateway (HTTP 502)\n", "code": 1}] if error else []
        self.serve(case, {RUN: [first, first, *later, *failure]})
        now = [0.0]
        slept: list[float] = []

        def sleep(seconds: float) -> None:
            slept.append(seconds)
            now[0] += seconds

        environment = dict(self.environment)
        if not summary:
            del environment["GITHUB_STEP_SUMMARY"]
        output = io.StringIO()
        with mock.patch.dict(os.environ, environment, clear=True), contextlib.redirect_stdout(output):
            code = windows_rerun.main(
                ["rerun", "--repo", REPO, "--run", str(RUN_ID)],
                clock=lambda: now[0],
                sleep=sleep,
                now=datetime(2026, 12, 7, tzinfo=UTC),
            )
        self.assertIn("::notice title=Windows runner rerun::Requested a rerun", output.getvalue())
        return code, slept

    def test_follow_success_deploys_documentation(self) -> None:
        """Dispatch the documentation deployment once attempt 2 of a main push succeeds."""
        running = {"run_attempt": 2, "status": "in_progress", "conclusion": None}
        code, slept = self.follow([running, {"run_attempt": 2, "conclusion": "success"}])
        self.assertEqual((code, slept), (0, [30.0]))
        dispatch = ["workflow", "run", "docs-deploy.yml", "--ref", "main", "--repo", REPO]
        self.assertEqual([call for call in self.calls() if call[0] == "workflow"], [dispatch])
        self.assertIn("Attempt 2 succeeded; dispatched docs-deploy.yml on main.", self.summary.read_text())
        listing = next(call for call in self.calls() if "--paginate" in call)
        self.assertIn("created=%3E%3D2026-11-30T00%3A00%3A00Z", listing[2])

    def test_follow_failure_skips_deployment(self) -> None:
        """Leave documentation alone when attempt 2 fails, without a step summary file."""
        code, slept = self.follow([{"run_attempt": 2, "conclusion": "failure"}], summary=False)
        self.assertEqual((code, slept), (0, []))
        self.assertFalse(any(call[0] == "workflow" for call in self.calls()))
        self.assertFalse(self.summary.exists())

    def test_follow_error_says_rerun_was_requested(self) -> None:
        """Report an API error after the request as a follow failure, not a refused rerun."""
        code, slept = self.follow([{"run_attempt": 2, "status": "in_progress", "conclusion": None}], error=True)
        self.assertEqual((code, slept), (1, [30.0]))
        summary = self.summary.read_text()
        self.assertIn("Requested the rerun, but following attempt 2 failed: gh: Bad gateway (HTTP 502).", summary)
        self.assertIn("If attempt 2 succeeds, dispatch docs-deploy.yml on main.", summary)
        self.assertFalse(any(call[0] == "workflow" for call in self.calls()))

    def test_follow_timeout(self) -> None:
        """Fail visibly when attempt 2 has not finished after forty minutes."""
        code, slept = self.follow([{"run_attempt": 1, "status": "completed"}])
        self.assertEqual(code, 1)
        self.assertEqual(len(slept), 80)
        self.assertIn("did not finish in 40 minutes", self.summary.read_text())
        self.assertFalse(any(call[0] == "workflow" for call in self.calls()))


if __name__ == "__main__":
    unittest.main()
