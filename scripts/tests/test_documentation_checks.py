"""Check executable documentation contracts through public script interfaces."""

import copy
import json
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from typing import Any

from scripts import check_docs

from tests.support import FAKE_SITE, SCRIPTS, copy_scripts, executable, invoke, tool_environment


def marked(name: str, content: str) -> str:
    """Wrap a known example in documentation markers."""
    return f"<!-- {name}:start -->\n```text\n{content}\n```\n<!-- {name}:end -->\n"


def tutorial_results() -> dict[str, Any]:
    """Model observable Java results while preserving independent external-tool boundaries."""
    answer = {"name": "answer", "type": "int", "value": 7, "final": False}
    box = {"name": "box", "type": "Main.Box", "value": {"ref": 59}, "final": False}
    field = {"name": "value", "type": "int", "value": 7, "final": False}
    steps: list[dict[str, Any]] = [
        {
            "line": line,
            "file": "Main.java",
            "method": "main",
            "stdout": output,
            "callStack": [{"methodName": "main", "locals": locals_}],
            "heap": {"59": {"kind": "object", "type": "Main$Box", "fields": [field]}},
        }
        for line, output, locals_ in ((6, "", []), (7, "", [box]), (8, "", [box, answer]), (9, "7\n", [box, answer]))
    ]
    steps[0]["callStack"].append({"methodName": "<init>", "locals": []})
    shared_locals = [
        {"name": "box", "type": "SharedReferences.Box", "value": {"ref": 72}, "final": False},
        {"name": "alias", "type": "SharedReferences.Box", "value": {"ref": 72}, "final": False},
        {"name": "copied", "type": "int", "value": 7, "final": False},
    ]
    shared_steps = [
        {
            "line": line,
            "file": "SharedReferences.java",
            "method": "main",
            "stdout": output,
            "callStack": [{"methodName": "main", "locals": copy.deepcopy(shared_locals[:count])}],
            "heap": {
                "72": {
                    "kind": "object",
                    "type": "SharedReferences$Box",
                    "fields": [{"name": "value", "type": "int", "value": value, "final": False}],
                }
            },
        }
        for line, count, value, output in (
            (6, 0, 7, ""),
            (7, 1, 7, ""),
            (8, 2, 7, ""),
            (9, 3, 7, ""),
            (10, 3, 9, ""),
            (11, 3, 9, "9\n"),
            (12, 3, 9, "9\n9\n"),
            (13, 3, 9, "9\n9\n7\n"),
        )
    ]
    chronological: list[dict[str, Any]] = [
        {
            "line": 4,
            "file": "Loop.java",
            "stdout": output,
            "callStack": [{"methodName": "main", "locals": [{"name": "i", "value": value}]}],
        }
        for value, output in enumerate(("", "0\n", "0\n1\n"))
    ]
    accumulated = copy.deepcopy(chronological)
    accumulated[-1]["stdout"] = "0\n1\n2\n"
    chronological.append(
        {
            "line": 6,
            "file": "Loop.java",
            "method": "main",
            "stdout": "0\n1\n2\n",
            "callStack": [{"methodName": "main", "locals": []}],
        }
    )
    snapshot_steps: list[dict[str, Any]] = [
        {
            "file": "SnapshotDemo.java",
            "stdout": output,
            "callStack": [{"methodName": "main", "locals": locals_}],
        }
        for output, locals_ in (
            ("", [{"name": "args", "value": {"ref": 1}}]),
            ("", [{"name": "args", "value": {"ref": 1}}, {"name": "value", "value": 7}]),
            ("8\n", [{"name": "args", "value": {"ref": 1}}, {"name": "value", "value": 8}]),
        )
    ]
    presentation = copy.deepcopy(snapshot_steps)
    for step in presentation:
        locals_ = step["callStack"][0]["locals"]
        locals_.pop(0)
        for item in locals_:
            item["binary"] = {"type": "int", "encoding": "twos-complement", "bits": f"{item['value']:032b}"}
    limits = dict.fromkeys(
        (
            "timeoutMillis",
            "snapshots",
            "outputBytes",
            "heapObjects",
            "elements",
            "traceBytes",
            "sourceBytes",
            "sourceFiles",
            "threads",
            "frames",
            "snapshotBytes",
        ),
        1,
    )
    main_thread = {"id": 1, "name": "main", "state": "WAITING", "callStack": [{"methodName": "main"}]}
    blocked_main = {"id": 1, "name": "main", "state": "RUNNABLE", "callStack": [{"methodName": "<init>"}]}
    worker = {"id": 2, "name": "worker", "state": "RUNNABLE", "callStack": [{"methodName": "lambda$main$0"}]}
    idle_worker = {"id": 2, "name": "worker", "state": "RUNNABLE", "callStack": []}
    thread_steps = [
        {"event": "thread_start", "threads": [blocked_main], "triggeringThreadId": 1, "stdout": ""},
        {"event": "step_line", "threads": [blocked_main, idle_worker], "triggeringThreadId": 2, "stdout": ""},
        {"event": "step_line", "threads": [blocked_main, worker], "triggeringThreadId": 2, "stdout": ""},
        {"event": "step_line", "threads": [worker], "triggeringThreadId": 2, "stdout": ""},
        {"event": "step_line", "threads": [main_thread, worker], "triggeringThreadId": 9, "stdout": ""},
        {"event": "step_line", "threads": [main_thread, worker], "triggeringThreadId": 2, "stdout": ""},
        {"event": "thread_death", "threads": [main_thread], "triggeringThreadId": 2, "stdout": ""},
        {"event": "main_exit", "threads": [main_thread], "triggeringThreadId": 1, "stdout": "42\n"},
    ]
    scores_frame = {
        "encoded_locals": {"scores": ["REF", 174], "name": ["REF", 176], "total": 252},
        "locals_attrs": {"name": {"type": "String"}},
    }
    scores_heap = {"174": ["LIST", 90, 85, 77], "176": ["INSTANCE", "String", ["___NO_LABEL!___", "Ada"]]}
    scores_step = {"stack_to_render": [scores_frame], "heap": scores_heap}
    recipe_limits = {
        "timeoutMillis": 5000,
        "snapshots": 1000,
        "outputBytes": 65536,
        "heapObjects": 1000,
        "elements": 100000,
        "traceBytes": 67108864,
        "sourceBytes": 262144,
        "sourceFiles": 128,
        "threads": 64,
        "frames": 4096,
        "snapshotBytes": 8388608,
    }
    array_list = ["INSTANCE", "java.util.ArrayList<java.lang.String>", ["elementData", ["REF", 2]], ["size", 1]]
    recipe_locals = [{"name": "label", "type": "String"}, {"name": "total", "value": 6, "binary": {"bits": "110"}}]
    return {
        "java_recipes": {
            "ServiceBudgets": {
                "status": "completed",
                "complete": True,
                "limits": recipe_limits,
                "diagnostics": ["FIELDS inspection uses raw fields for collections and wrappers."],
                "trace": {"trace": [{"heap": {"1": [*array_list, ["modCount", 1]]}}]},
            },
            "BundleInput": "completed\nHello, Ada! Hello, Ada!\n",
            "FormatChoices": {"format": "modern", "steps": [{}, {"callStack": [{"locals": recipe_locals}]}]},
            "HandleOutcomes": (
                "completed; snapshots kept: 1\nstopped by snapshot_limit; snapshots kept: 3\n"
                "failed with compile_error; snapshots kept: 0\n"
            ),
            "BatchJobs": "ada: completed\nloop: stopped (snapshot_limit)\n",
        },
        "visualize": {"code": "source", "trace": [scores_step]},
        "visualize_steps": {"code": "source", "trace": [{}, {}, {}, {}, scores_step]},
        "batch_requests": {"default": {"status": "completed", "complete": True, "stdout": "42\n"}},
        "threads": {"format": "modern", "entryFile": "Workers.java", "steps": thread_steps},
        "first": {"format": "modern", "entryFile": "Main.java", "steps": steps},
        "shared": {"format": "modern", "entryFile": "SharedReferences.java", "steps": shared_steps},
        "latest": {"format": "modern", "entryFile": "Loop.java", "breakpoints": {"4": accumulated[-1]}},
        "accumulated": {"format": "modern", "entryFile": "Loop.java", "breakpoints": {"4": accumulated}},
        "chronological": {"format": "modern", "entryFile": "Loop.java", "steps": chronological},
        "locations": [{"lineNumber": 4, "validBreakpoint": True, "lineContent": "            System.out.println(i);"}],
        "final": {"format": "modern", "entryFile": "SnapshotDemo.java", "steps": [snapshot_steps[-1]]},
        "snapshots": {"format": "modern", "entryFile": "SnapshotDemo.java", "steps": snapshot_steps},
        "presentation": {"format": "modern", "entryFile": "SnapshotDemo.java", "steps": presentation},
        "input": {
            "format": "modern",
            "entryFile": "Greeting.java",
            "stdin": "Ada\n",
            "steps": [{"stdout": "Hello, Ada!\n", "stdinConsumed": "Ada\n"}],
        },
        "dependency": {
            "format": "modern",
            "entryFile": "UseHelper.java",
            "steps": [{"file": "UseHelper.java", "stdout": "42\n"}],
        },
        "multifile": {
            "format": "modern",
            "entryFile": "demo/Main.java",
            "steps": [{"stdout": "42\n"}],
            "sources": {"demo/Helper.java": "helper", "demo/Main.java": "main"},
        },
        "partial": {
            "schemaVersion": 1,
            "status": "stopped",
            "complete": False,
            "stopReason": "snapshot_limit",
            "limits": limits,
            "trace": {"steps": [snapshot_steps[0]]},
        },
    }


class DocumentationChecksTests(unittest.TestCase):
    """Test documentation success, drift detection, and child-process failure."""

    def setUp(self) -> None:
        """Create documentation and a deterministic external Java stand-in."""
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        copy_scripts(self.root)
        (self.root / "target").mkdir()
        (self.root / "target/code-tracer.jar").touch()
        (self.root / "examples").mkdir()
        shutil.copy2(SCRIPTS.parent / "examples/verify.py", self.root / "examples/verify.py")
        (self.root / "docs/reference").mkdir(parents=True)
        (self.root / "docs/tutorials").mkdir()
        (self.root / "docs/guides").mkdir()
        trace = {
            "format": "modern",
            "steps": [{"heap": {"1": {"type": "Person"}}}],
            "entryFile": "Main.java",
            "sources": {"Main.java": "source"},
        }
        data = json.dumps(trace)
        (self.root / "trace.json").write_text(data)
        quickstart = marked("quickstart", f"printf '%s' '{data}'")
        (self.root / "README.md").write_text(
            quickstart + "[Local](docs/reference/output.md) [Web](https://example.test)\n"
        )
        (self.root / "HACKING.md").write_text("[Fragment](#local) [Mail](mailto:docs@example.test)\n")
        for name in (
            "first-trace",
            "read-a-trace",
            "trace-shared-references",
            "trace-a-loop",
            "java-integration",
            "batch-jobs",
        ):
            shutil.copy2(SCRIPTS.parent / f"docs/tutorials/{name}.md", self.root / f"docs/tutorials/{name}.md")
        for name in ("tracing", "installation", "batch-requests", "java-recipes", "visualize-a-trace"):
            shutil.copy2(SCRIPTS.parent / f"docs/guides/{name}.md", self.root / f"docs/guides/{name}.md")
        # Links are tested separately; keep the tutorial example blocks without their prose.
        for path in [*(self.root / "docs/tutorials").glob("*.md"), *(self.root / "docs/guides").glob("*.md")]:
            text = path.read_text()
            path.write_text("\n".join(re.findall(r"<!-- .*?:start -->.*?<!-- .*?:end -->", text, re.S)))
        with zipfile.ZipFile(self.root / "target/code-tracer-bin.zip", "w") as archive:
            archive.writestr("code-tracer/code-tracer.jar", "stand-in JAR")
        (self.root / "docs/reference/output.md").write_text(
            marked("source", "public class Main {}") + marked("modern", data) + marked("pytutor", data)
        )
        (self.root / "docs/reference/batch.md").write_text('```json\n{"id":"hello"}\n```\n')
        (self.root / "docs/BOUNDED_TRACING.md").write_text("Budgets")
        self.env = tool_environment(self.root)
        (self.root / "tutorial-results.json").write_text(json.dumps(tutorial_results()))
        executable(
            self.root / "bin/javac",
            """
import sys
from pathlib import Path
if '--version' in sys.argv:
    print('javac 25.0.1')
elif 'Helper.java' in sys.argv:
    assert sys.argv[1:] == ['-d', 'classes', 'Helper.java']
    assert 'package teaching;' in Path('Helper.java').read_text()
    Path('classes/teaching').mkdir()
    Path('classes/teaching/Helper.class').touch()
else:
    Path(sys.argv[-1]).with_suffix('.class').touch()
""",
        )
        executable(
            self.root / "bin/jar",
            """
import sys
from pathlib import Path
assert sys.argv[1:] == ['--create', '--file', 'helper.jar', '-C', 'classes', '.']
assert Path('classes/teaching/Helper.class').is_file()
Path('helper.jar').touch()
""",
        )
        executable(
            self.root / "bin/java",
            """
import json, os, re, sys
from pathlib import Path
results = json.loads((Path(__file__).resolve().parents[1] / 'tutorial-results.json').read_text())
if '-XshowSettings:properties' in sys.argv:
    if not os.environ.get('MISSING_JAVA_HOME'):
        home = os.environ.get('DISCOVERED_JAVA_HOME', str(Path(__file__).resolve().parents[1]))
        print('    java.home = ' + home, file=sys.stderr)
elif '--version' in sys.argv:
    root = Path(__file__).resolve().parents[1]
    with (root / 'jdk-commands.jsonl').open('a') as stream:
        stream.write(json.dumps({'args': sys.argv, 'java_home': os.environ.get('JAVA_HOME'),
                                 'resolved_home': str(Path(os.environ['JAVA_HOME']).resolve()),
                                 'path': os.environ['PATH'], 'cwd': str(Path.cwd())}) + '\\n')
    if '-jar' in sys.argv:
        assert sys.argv[1:] == ['-jar', 'code-tracer.jar', '--version']
        assert Path('code-tracer.jar').is_file()
        print('unexpected output' if os.environ.get('BAD_TRACER_VERSION') else 'code-tracer 4.2.0-SNAPSHOT (abc123)')
    elif not os.environ.get('EMPTY_JAVA_VERSION'):
        print('openjdk 25.0.1')
elif '--help' in sys.argv:
    print('Usage: tracer')
elif 'TraceExample' in sys.argv:
    assert Path('TraceExample.class').is_file()
    print(json.dumps({'status': 'completed', 'complete': True, 'stdout': 'hello\\n', 'trace': {'steps': []}}))
elif sys.argv[-1] in results['java_recipes']:
    assert Path(sys.argv[-1] + '.class').is_file()
    output = results['java_recipes'][sys.argv[-1]]
    print(output if isinstance(output, str) else json.dumps(output), end='' if isinstance(output, str) else '\\n')
elif 'Main.java' in sys.argv:
    trace = results['first']
    trace['sources'] = {'Main.java': Path('Main.java').read_text()}
    print(json.dumps(trace))
elif 'SharedReferences.java' in sys.argv:
    trace = results['shared']
    trace.setdefault('sources', {'SharedReferences.java': Path('SharedReferences.java').read_text()})
    print(json.dumps(trace))
elif 'Loop.java' in sys.argv:
    mode = ('locations' if 'list-breakpoints' in sys.argv else
            'chronological' if '--all-breakpoints' in sys.argv else
            'accumulated' if '--accumulate-breakpoints' in sys.argv else 'latest')
    trace = results[mode]
    if mode != 'locations':
        trace['sources'] = {'Loop.java': Path('Loop.java').read_text()}
    print(json.dumps(trace))
elif 'SnapshotDemo.java' in sys.argv:
    mode = ('partial' if '--result-envelope' in sys.argv else
            'presentation' if '--include-primitive-bits' in sys.argv else
            'snapshots' if '--all-breakpoints' in sys.argv else 'final')
    trace = results[mode]
    if mode != 'partial':
        trace['sources'] = {'SnapshotDemo.java': Path('SnapshotDemo.java').read_text()}
    print(json.dumps(trace))
    if mode == 'partial':
        sys.exit(3)
elif 'Greeting.java' in sys.argv:
    assert '--stdin-file' in sys.argv
    assert sys.argv[sys.argv.index('--stdin-file') + 1] == 'input.txt'
    assert Path('input.txt').read_text() == 'Ada\\n'
    trace = results['input']
    trace['sources'] = {'Greeting.java': Path('Greeting.java').read_text()}
    print(json.dumps(trace))
elif 'UseHelper.java' in sys.argv:
    assert Path('helper.jar').is_file()
    assert sys.argv[sys.argv.index('--class-path') + 1] == 'helper.jar'
    trace = results['dependency']
    trace['sources'] = {'UseHelper.java': Path('UseHelper.java').read_text()}
    print(json.dumps(trace))
elif 'Workers.java' in sys.argv:
    assert '--multithread' in sys.argv and sys.argv[sys.argv.index('--format') + 1] == 'modern'
    trace = results['threads']
    trace['sources'] = {'Workers.java': Path('Workers.java').read_text()}
    print(json.dumps(trace))
elif 'Scores.java' in sys.argv:
    assert '--remove-main-args' in sys.argv and sys.argv[sys.argv.index('--type-style') + 1] == 'simple'
    print(json.dumps(results['visualize_steps' if '--all-breakpoints' in sys.argv else 'visualize']))
elif 'trace' in sys.argv and 'code-tracer.jar' in sys.argv:
    source = sys.stdin.read()
    assert source == Path('submission.txt').read_text()
    trace = results['multifile']
    trace['sources'] = dict(re.findall(r'^// --- ([^\\n]+) ---\\n(.*?)(?=^// --- |\\Z)', source, re.M | re.S))
    print(json.dumps(trace))
elif 'batch-trace' in sys.argv and '--input' in sys.argv:
    assert sys.argv[sys.argv.index('--input') + 1] == 'requests.ndjson'
    for line in Path('requests.ndjson').read_text().splitlines():
        request = json.loads(line)
        outcomes = results['batch_requests']
        print(json.dumps({'id': request['id'], 'result': outcomes.get(request['id'], outcomes['default'])}))
elif 'batch-trace' in sys.argv and Path('jobs.ndjson').exists():
    print(json.dumps({'id': 'hello', 'result': {'status': 'completed', 'complete': True, 'stdout': '42\\n'}}))
    print(json.dumps({'id': 'broken', 'result': {'status': 'failed', 'complete': False, 'diagnostics': ['error']}}))
elif 'batch-trace' in sys.argv:
    print(json.dumps({'id': 'hello', 'result': {'status': 'completed'}}))
else:
    trace = json.loads(Path('trace.json').read_text())
    if '--result-envelope' in sys.argv:
        trace = {'schemaVersion': 1, 'status': 'completed', 'complete': True, 'trace': trace,
                 'limits': {'timeoutMillis': 5000, 'snapshots': 0}}
    print(json.dumps(trace))
""",
        )

    def test_update_then_validate_and_detect_help_drift(self) -> None:
        """Run the documented examples and reject executable/reference disagreement."""
        result = invoke(self.root, "check_docs.py", "--update-cli", env=self.env)
        self.assertEqual(result.returncode, 0, result.stderr)
        result = invoke(self.root, "check_docs.py", env=self.env)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("JSON examples, and batch request passed", result.stdout)
        path = self.root / "docs/reference/cli.md"
        path.write_text(path.read_text().replace("Usage: tracer", "Usage: obsolete"))
        result = invoke(self.root, "check_docs.py", env=self.env)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("-Usage: obsolete", result.stderr)
        self.assertIn("+Usage: tracer", result.stderr)

    def test_jdk_setup_uses_reported_home_with_spaces_and_one_selected_environment(self) -> None:
        """Follow the JVM's reported home rather than assuming its launcher location owns the JDK."""
        home = self.root / "actual JDK home"
        (home / "bin").mkdir(parents=True)
        for tool in ("java", "javac"):
            (home / "bin" / tool).symlink_to(self.root / "bin" / tool)
        result = invoke(self.root, "check_docs.py", "--update-cli", env=dict(self.env, DISCOVERED_JAVA_HOME=str(home)))
        self.assertEqual(result.returncode, 0, result.stderr)
        records = [json.loads(line) for line in (self.root / "jdk-commands.jsonl").read_text().splitlines()]
        self.assertEqual(len(records), 6)
        self.assertEqual(sum("-jar" in record["args"] for record in records), 3)
        for record in records:
            self.assertEqual(record["resolved_home"], str(home.resolve()))
            self.assertIn("selected JDK with spaces", record["java_home"])
            self.assertEqual(record["args"][0], record["java_home"] + "/bin/java")
            self.assertEqual(record["path"].split(":")[0], record["java_home"] + "/bin")
            self.assertEqual(Path(record["cwd"]).name, "code-tracer")

    def test_jdk_setup_rejects_missing_discovery_incomplete_jdk_and_invalid_tool_evidence(self) -> None:
        """Fail when the current JVM cannot establish a full JDK or the checkpoint output is absent."""
        for variable, message in (
            ("MISSING_JAVA_HOME", "Cannot discover the running JDK"),
            ("EMPTY_JAVA_VERSION", "Verify explicit and PATH Java tool versions"),
            ("BAD_TRACER_VERSION", "Selected Java must run the packaged tracer"),
        ):
            with self.subTest(variable=variable):
                result = invoke(self.root, "check_docs.py", "--update-cli", env=dict(self.env, **{variable: "1"}))
                self.assertNotEqual(result.returncode, 0)
                self.assertIn(message, result.stderr)
        compiler = self.root / "bin/javac"
        compiler.chmod(0o644)
        result = invoke(self.root, "check_docs.py", "--update-cli", env=self.env)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("A full executable JDK is required", result.stderr)

    def test_jdk_snippets_reject_lost_selection_quoting_or_checkpoint_evidence(self) -> None:
        """Execute altered documentation verbatim and detect wrong paths, missing output, and failed commands."""
        path = self.root / "docs/guides/installation.md"
        original = path.read_text()
        changes = [
            (original.replace("<!-- jdk-inspect-bash:end -->", ""), "jdk-inspect-bash: missing"),
            (original.replace("'/path/to/your/jdk'", "'/different/placeholder'"), "documented placeholder"),
            (original.replace('export PATH="$JAVA_HOME/bin:$PATH"', ""), "exit 1"),
            (
                original.replace('"$JAVA_HOME/bin/java" --version', "$JAVA_HOME/bin/java --version"),
                "No such file or directory",
            ),
            (
                original.replace(check_docs.block(original, "jdk-inspect-bash"), "printf inspected"),
                "JDK inspection must show current selection",
            ),
            (
                original.replace(
                    check_docs.block(original, "jdk-inspect-bash"),
                    check_docs.block(original, "jdk-inspect-bash").replace("type -a java javac", "type -a java"),
                ),
                "JDK inspection must show current selection",
            ),
            (original.replace('"$JAVA_HOME/bin/javac" --version\n', ""), "Verify explicit and PATH Java tool versions"),
            (
                original.replace(
                    check_docs.block(original, "jdk-verify-bash"), "java --version\njavac --version\n" * 2
                ),
                "Verify selected Java executable paths",
            ),
            (
                original.replace(check_docs.block(original, "jdk-tracer-bash"), "printf 'wrong checkpoint\\n'"),
                "Explicit and PATH tracer installation checkpoints",
            ),
            (
                original.replace(
                    check_docs.block(original, "jdk-verify-bash"),
                    check_docs.block(original, "jdk-verify-bash") + "\nfalse\ntrue",
                ),
                "exit 1",
            ),
        ]
        for content, message in changes:
            with self.subTest(message=message):
                path.write_text(content)
                result = invoke(self.root, "check_docs.py", "--update-cli", env=self.env)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn(message, result.stderr)

    def test_jdk_markers_require_an_executable_fenced_block(self) -> None:
        """Reject a marker pair whose example was replaced with unfenced prose."""
        path = self.root / "docs/guides/installation.md"
        original = path.read_text()
        inspection = check_docs.block(original, "jdk-inspect-bash")
        path.write_text(original.replace("```sh\n" + inspection + "\n```", "Inspect the current Java selection."))
        result = invoke(self.root, "check_docs.py", "--update-cli", env=self.env)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("jdk-inspect-bash: missing code block", result.stderr)

    def test_manual_cli_section_survives_help_updates_and_stays_link_checked(self) -> None:
        """Preserve authored bytes through regeneration while checking help drift and manual links."""
        result = invoke(self.root, "check_docs.py", "--update-cli", env=self.env)
        self.assertEqual(result.returncode, 0, result.stderr)
        path = self.root / "docs/reference/cli.md"
        generated = path.read_bytes()
        manual = (
            b"\r\n<!-- cli-reference:manual -->\r\n\r\n## Binary dependencies\r\n"
            b"[Budgets](../BOUNDED_TRACING.md)\nKeep this spacing.  \r\n"
            b"\n<!-- cli-reference:manual -->\nThis second marker remains authored text.\n"
        )
        path.write_bytes(generated.replace(b"\n", b"\r\n") + manual)
        result = invoke(self.root, "check_docs.py", env=self.env)
        self.assertEqual(result.returncode, 0, result.stderr)

        java = self.root / "bin/java"
        java.write_text(java.read_text().replace("Usage: tracer", "Usage: changed"))
        result = invoke(self.root, "check_docs.py", env=self.env)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("-Usage: tracer", result.stderr)
        self.assertIn("+Usage: changed", result.stderr)

        result = invoke(self.root, "check_docs.py", "--update-cli", env=self.env)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(path.read_bytes(), generated.replace(b"Usage: tracer", b"Usage: changed") + manual)
        result = invoke(self.root, "check_docs.py", env=self.env)
        self.assertEqual(result.returncode, 0, result.stderr)

        path.write_bytes(path.read_bytes() + b"[Missing](absent.md)\n")
        result = invoke(self.root, "check_docs.py", env=self.env)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("docs/reference/cli.md: missing absent.md", result.stderr)

    def test_only_standalone_manual_markers_separate_the_generated_reference(self) -> None:
        """Reject unmarked prose and misleading inline markers instead of hiding generated drift."""
        result = invoke(self.root, "check_docs.py", "--update-cli", env=self.env)
        self.assertEqual(result.returncode, 0, result.stderr)
        path = self.root / "docs/reference/cli.md"
        generated = path.read_text()
        for suffix in (
            "\nUnmarked authored text\n",
            "\ninline <!-- cli-reference:manual -->\n",
            "\n<!-- cli-reference:manual --> trailing text\n",
            "\n <!-- cli-reference:manual -->\n",
        ):
            with self.subTest(suffix=suffix):
                path.write_text(generated + suffix)
                result = invoke(self.root, "check_docs.py", env=self.env)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("--- docs/reference/cli.md", result.stderr)

        # A misplaced exact boundary must not hide generated help behind the manual section.
        path.write_text("# CLI reference\n\n<!-- cli-reference:manual -->\n" + generated)
        result = invoke(self.root, "check_docs.py", env=self.env)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("+Usage: tracer", result.stderr)

        # A final standalone marker with no authored content or final newline is also valid.
        path.write_text(generated + "\n<!-- cli-reference:manual -->")
        result = invoke(self.root, "check_docs.py", env=self.env)
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_missing_links_and_build_are_reported(self) -> None:
        """Identify broken local destinations and explain how to obtain the executable."""
        (self.root / "HACKING.md").write_text("[Missing](absent.md)\n")
        result = invoke(self.root, "check_docs.py", "--update-cli", env=self.env)
        self.assertIn("HACKING.md: missing absent.md", result.stderr)
        (self.root / "target/code-tracer-bin.zip").unlink()
        result = invoke(self.root, "check_docs.py", env=self.env)
        self.assertIn("including the binary ZIP", result.stderr)
        (self.root / "target/code-tracer.jar").unlink()
        result = invoke(self.root, "check_docs.py", env=self.env)
        self.assertIn("Build the JAR first", result.stderr)

    def test_missing_batch_json_has_an_actionable_diagnostic(self) -> None:
        """Require a JSON block rather than executing arbitrary fenced prose as a request."""
        (self.root / "docs/reference/batch.md").write_text("```text\nnot JSON\n```\n")
        result = invoke(self.root, "check_docs.py", "--update-cli", env=self.env)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("batch: missing JSON code block", result.stderr)

    def test_packaged_tutorial_detects_incorrect_output_and_compile_failure(self) -> None:
        """Reject changed guest output and failures compiling the documented Java consumer."""
        path = self.root / "tutorial-results.json"
        original = path.read_text()
        data = json.loads(original)
        data["first"]["steps"][-1]["stdout"] = "8\n"
        path.write_text(json.dumps(data))
        result = invoke(self.root, "check_docs.py", "--update-cli", env=self.env)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("AssertionError", result.stderr)
        path.write_text(original)
        executable(
            self.root / "bin/javac",
            """
import sys
if '--version' in sys.argv:
    print('javac 25.0.1')
else:
    sys.stderr.write('bad Java example')
    sys.exit(1)
""",
        )
        result = invoke(self.root, "check_docs.py", env=self.env)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("bad Java example", result.stderr)

    def test_reading_excerpts_must_match_actual_local_and_field_objects(self) -> None:
        """Reject edited JSON teaching excerpts while allowing arbitrary captured identities."""
        path = self.root / "docs/tutorials/read-a-trace.md"
        original = path.read_text()
        for marker in ("reading-answer", "reading-field"):
            with self.subTest(marker=marker):
                excerpt = check_docs.block(original, marker)
                changed = json.loads(excerpt)
                changed["value"] = 8
                path.write_text(original.replace(excerpt, json.dumps(changed)))
                result = invoke(self.root, "check_docs.py", "--update-cli", env=self.env)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("excerpt differs", result.stderr)
        path.write_text(original)
        results = tutorial_results()
        for step in results["first"]["steps"]:
            step["heap"]["913"] = step["heap"].pop("59")
            for frame in step["callStack"]:
                for item in frame["locals"]:
                    if item["name"] == "box":
                        item["value"]["ref"] = 913
        results["first"]["steps"].insert(0, copy.deepcopy(results["first"]["steps"][0]))
        (self.root / "tutorial-results.json").write_text(json.dumps(results))
        result = invoke(self.root, "check_docs.py", env=self.env)
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_shared_references_accept_arbitrary_ids_unrelated_snapshots_and_platform_newlines(self) -> None:
        """Locate checkpoints by their source and main method, independent of incidental trace positions."""
        data = tutorial_results()
        steps = data["shared"]["steps"]
        for step in steps:
            step["heap"]["9013"] = step["heap"].pop("72")
            step["heap"]["unused"] = {"kind": "object", "type": "Unrelated", "fields": []}
            step["stdout"] = step["stdout"].replace("\n", "\r\n")
            for item in step["callStack"][0]["locals"]:
                if item["name"] in {"box", "alias"}:
                    item["value"]["ref"] = 9013
        # Wrong-file and constructor stops can share a teaching line without being its main checkpoint.
        for key, value in (("file", "Other.java"), ("method", "<init>"), ("line", 3)):
            unrelated = copy.deepcopy(next(step for step in steps if step["line"] == 7))
            unrelated[key] = value
            unrelated["callStack"].insert(0, {"methodName": "<init>", "locals": []})
            steps.insert(0, unrelated)
        (self.root / "tutorial-results.json").write_text(json.dumps(data))
        result = invoke(self.root, "check_docs.py", "--update-cli", env=self.env)
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_shared_reference_markers_guard_teaching_lines_output_and_capture_order(self) -> None:
        """Detect documentation drift and reordered evidence without requiring literal heap identities."""
        path = self.root / "docs/tutorials/trace-shared-references.md"
        original = path.read_text()
        for content, message in (
            (original.replace("<!-- shared-command:end -->", ""), "shared-command: missing"),
            (original.replace("> shared-references.json", "> another.json"), "shared-references.json"),
            (original.replace("        Box alias = box;", "\n        Box alias = box;"), "teaching line numbers"),
            (
                original.replace("        System.out.println(copied);", "        System.out.println(copied);\n"),
                "main-exit line",
            ),
            (original.replace(check_docs.block(original, "shared-output"), "9\n9\n9"), "output example must show"),
        ):
            with self.subTest(message=message):
                path.write_text(content)
                result = invoke(self.root, "check_docs.py", "--update-cli", env=self.env)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn(message, result.stderr)
        path.write_text(original)
        data = tutorial_results()
        steps = data["shared"]["steps"]
        mutated = next(step for step in steps if step["line"] == 10)
        steps.remove(mutated)
        steps.insert(0, mutated)
        (self.root / "tutorial-results.json").write_text(json.dumps(data))
        result = invoke(self.root, "check_docs.py", "--update-cli", env=self.env)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("checkpoints must follow source order", result.stderr)

    def test_missing_learning_path_markers_and_output_files_fail(self) -> None:
        """Never accept an unterminated example or reuse absent saved trace evidence."""
        path = self.root / "docs/tutorials/trace-a-loop.md"
        original = path.read_text()
        for suffix in ("start", "end"):
            with self.subTest(suffix=suffix):
                path.write_text(original.replace(f"<!-- loop-latest:{suffix} -->", ""))
                result = invoke(self.root, "check_docs.py", "--update-cli", env=self.env)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("loop-latest: missing start or end marker", result.stderr)
        path.write_text(original.replace("> latest.json", "> renamed.json"))
        result = invoke(self.root, "check_docs.py", env=self.env)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("latest.json", result.stderr)

    def test_maven_verification_checks_examples_build_and_rendered_links(self) -> None:
        """Run real checkers around external tools and reject invalid examples and rendered output."""
        site = self.root / "src/site"
        site.mkdir(parents=True)
        (site / "versions.json").write_text("[]")
        (self.root / "pom.xml").write_text(
            '<project xmlns="http://maven.apache.org/POM/4.0.0">'
            "<version>1.0.0-SNAPSHOT</version><properties>"
            "<maven-site-plugin.version>3.22.0</maven-site-plugin.version></properties></project>"
        )
        (site / "resources").mkdir()
        (site / "resources/dependencies.js").write_text("")
        (site / "resources/dependencies.css").write_text("")
        (site / "landing").mkdir()
        (site / "landing/index.md").write_text("# Home")
        (site / "site.xml").write_text("<site><body/></site>")
        (site / "navigation.json").write_text('{"docs":["index"]}')
        (self.root / "docs/index.md").write_text("# Current guide")
        self.env["DOCS_TEST_RENDERER"] = FAKE_SITE
        subprocess.run(["git", "init", "-q", str(self.root)], check=True)
        subprocess.run(["git", "add", "."], cwd=self.root, check=True)
        subprocess.run(
            [
                "git",
                "-c",
                "user.name=Tests",
                "-c",
                "user.email=tests@example.invalid",
                "-c",
                "commit.gpgsign=false",
                "commit",
                "-qm",
                "Fixture",
            ],
            cwd=self.root,
            check=True,
        )
        executable(
            self.root / "mvnw",
            """
import os, sys
from pathlib import Path
if "site:site" in sys.argv:
    exec(os.environ["DOCS_TEST_RENDERER"])
if 'dependency:tree' in sys.argv:
    prefix = '-Ddependency.docs.outputDirectory='
    output = Path(next(arg.removeprefix(prefix) for arg in sys.argv if arg.startswith(prefix)))
    (output / 'tree.json').write_text('{"artifactId": "cs1302-tracer", "children": []}')
    (output / 'metadata.json').write_text('{"dependencies": []}')
else:
    assert '-P!docsite' in sys.argv
    output = Path('target/reports/apidocs')
    output.mkdir(parents=True, exist_ok=True)
    for name in ('index.html', 'search.html', 'element-list'):
        (output / name).write_text('API')
""",
        )
        (self.root / "LICENSE").write_text("MIT License\n")
        authoring = self.root / "docs/contributing/documentation-authoring.md"
        authoring.parent.mkdir(exist_ok=True)
        authoring.write_text("# Authoring\n\n## Maintain license and dependency pages\n")
        (authoring.parent / "development.md").write_text("# Development\n\n## Maven CLI launcher\n")
        result = invoke(self.root, "dependency_docs.py", "update", env=self.env)
        self.assertEqual(result.returncode, 0, result.stderr)
        result = invoke(self.root, "check_docs.py", "--update-cli", env=self.env)
        self.assertEqual(result.returncode, 0, result.stderr)
        result = invoke(self.root, "docs_site.py", "verify", env=self.env)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("Packaged tutorials passed", result.stdout)
        self.assertIn("Validated links", result.stdout)
        manifest = self.root / "target/pages/release-manifest.json"
        self.assertEqual(json.loads(manifest.read_text())["mode"], "preview")
        records = self.root / "published releases.json"
        records.write_text("[]")
        published = dict(self.env, DOCSITE_MODE="published", DOCSITE_RELEASES=str(records))
        result = invoke(self.root, "docs_site.py", "verify", env=published)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(manifest.read_text())["mode"], "published")
        result = invoke(self.root, "docs_site.py", "verify", env=dict(self.env, BAD_SITE="1"))
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("missing /cs1302-tracer/", result.stderr)
        shutil.rmtree(self.root / "target/generated-api")
        (self.root / "README.md").write_text("[Missing](absent.md)")
        result = invoke(self.root, "docs_site.py", "verify", env=self.env)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("missing absent.md", result.stderr)
        self.assertFalse((self.root / "target/generated-api").exists())

    def test_command_failure_preserves_exit_status_and_stderr(self) -> None:
        """Explain a failed documentation child process and enforce expected exit codes."""
        with self.assertRaisesRegex(RuntimeError, "exit 7\\nfailed"):
            check_docs.run([sys.executable, "-c", "import sys; sys.stderr.write('failed'); sys.exit(7)"])
        with self.assertRaisesRegex(RuntimeError, "exit 0"):
            check_docs.run([sys.executable, "-c", "import sys; sys.exit(0)"], expected_status=3)

    def test_command_timeout_terminates_the_child(self) -> None:
        """Bound a stalled documentation command through its process interface."""
        with self.assertRaisesRegex(RuntimeError, "Documentation command timed out"):
            check_docs.run([sys.executable, "-c", "import time; time.sleep(60)"], timeout=0.1)
