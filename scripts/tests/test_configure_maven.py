"""Verify safe, repeatable Maven settings updates without real credentials."""

import os
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path
from unittest.mock import patch

from scripts.configure_maven import MIRROR, OPS_MIRROR_ID, OPS_MIRROR_OF, configure

MIRROR_ENV_VARS = ("MAVEN_MIRROR_URL", "MAVEN_MIRROR_USERNAME", "MAVEN_MIRROR_PASSWORD")
SYNTHETIC_OPS_ENV = {
    "MAVEN_MIRROR_URL": "https://mirror.example.test/central",
    "MAVEN_MIRROR_USERNAME": "ci-user-example",
    "MAVEN_MIRROR_PASSWORD": "ci-password-example",
}


def _clean_env(overrides: dict[str, str] | None = None) -> dict[str, str]:
    """Return a copy of os.environ without MAVEN_MIRROR_* vars, plus optional overrides."""
    env = {key: value for key, value in os.environ.items() if key not in MIRROR_ENV_VARS}
    if overrides:
        env.update(overrides)
    return env


class MavenSettingsTests(unittest.TestCase):
    """Exercise merging, backup, preservation, ops mirror, fork fallback, and failures with real files."""

    def test_create_and_repeat_fallback(self) -> None:
        """Create absent settings with the JVNet fallback, then leave it untouched on repeat."""
        with patch.dict(os.environ, _clean_env(), clear=True), tempfile.TemporaryDirectory() as directory:
            settings = Path(directory) / "new/settings.xml"
            self.assertIsNone(configure(settings))
            original = settings.read_bytes()
            self.assertIsNone(configure(settings))
            self.assertEqual(settings.read_bytes(), original)
            root = ET.parse(settings).getroot()
            self.assertEqual(root.findtext("mirrors/mirror/id"), "central-for-jvnet-releases")
            self.assertEqual(root.findtext("mirrors/mirror/mirrorOf"), "jvnet-nexus-releases")
            self.assertIsNone(root.find("servers"))

    def test_preserve_and_replace_fallback(self) -> None:
        """Preserve credentials, profiles, comments, and unrelated mirrors while cleaning stale ops entries."""
        for namespace in ("", ' xmlns="http://maven.apache.org/SETTINGS/1.3.0"'):
            with (
                patch.dict(os.environ, _clean_env(), clear=True),
                self.subTest(namespace=namespace),
                tempfile.TemporaryDirectory() as directory,
            ):
                settings = Path(directory) / "settings.xml"
                original = f"""<settings{namespace}>
                  <!-- retained comment -->
                  <servers>
                    <server><id>github</id><password>synthetic-secret</password></server>
                    <server><id>{OPS_MIRROR_ID}</id><username>stale</username><password>stale</password></server>
                  </servers>
                  <profiles><profile><id>local</id></profile></profiles>
                  <mirrors>
                    <mirror><id>other</id><mirrorOf>other-repo</mirrorOf><url>https://example.org</url></mirror>
                    <mirror><id>{OPS_MIRROR_ID}</id><mirrorOf>{OPS_MIRROR_OF}</mirrorOf><url>https://old-ops.example.test</url></mirror>
                    <mirror><id>central-for-jvnet-releases</id><url>https://old.example.org</url></mirror>
                    <mirror><id>duplicate</id><mirrorOf>jvnet-nexus-releases</mirrorOf></mirror>
                  </mirrors>
                </settings>""".encode()
                settings.write_bytes(original)
                backup = configure(settings)
                assert backup is not None
                self.assertEqual(backup.read_bytes(), original)
                self.assertEqual(backup.stat().st_mode & 0o777, 0o600)
                self.assertEqual(settings.stat().st_mode & 0o777, 0o600)
                root = ET.parse(settings).getroot()
                servers = root.findall("{*}servers/{*}server")
                self.assertEqual(len(servers), 1)
                self.assertEqual(servers[0].findtext("{*}id"), "github")
                self.assertEqual(servers[0].findtext("{*}password"), "synthetic-secret")
                self.assertEqual(root.findtext("{*}profiles/{*}profile/{*}id"), "local")
                mirrors = root.findall("{*}mirrors/{*}mirror")
                self.assertEqual(len(mirrors), 2)
                self.assertEqual(mirrors[0].findtext("{*}url"), "https://example.org")
                self.assertEqual(mirrors[1].findtext("{*}id"), "central-for-jvnet-releases")
                self.assertIn("retained comment", settings.read_text())
                self.assertIsNone(configure(settings))

    def test_ops_mirror_create_update_and_fallback(self) -> None:
        """Configure ops-maven-central with env interpolation, preserve unrelated servers, and fall back cleanly."""
        for namespace in ("", ' xmlns="http://maven.apache.org/SETTINGS/1.3.0"'):
            with self.subTest(namespace=namespace), tempfile.TemporaryDirectory() as directory:
                settings = Path(directory) / "settings.xml"
                with patch.dict(os.environ, _clean_env(SYNTHETIC_OPS_ENV), clear=True):
                    self.assertIsNone(configure(settings))
                    text = settings.read_text()
                    self.assertNotIn("ci-user-example", text)
                    self.assertNotIn("ci-password-example", text)
                    root = ET.parse(settings).getroot()
                    self.assertEqual(root.findtext("{*}mirrors/{*}mirror/{*}id"), OPS_MIRROR_ID)
                    self.assertEqual(root.findtext("{*}mirrors/{*}mirror/{*}mirrorOf"), OPS_MIRROR_OF)
                    self.assertEqual(
                        root.findtext("{*}mirrors/{*}mirror/{*}url"), "https://mirror.example.test/central"
                    )
                    self.assertEqual(root.findtext("{*}servers/{*}server/{*}id"), OPS_MIRROR_ID)
                    self.assertEqual(root.findtext("{*}servers/{*}server/{*}username"), "${env.MAVEN_MIRROR_USERNAME}")
                    self.assertEqual(root.findtext("{*}servers/{*}server/{*}password"), "${env.MAVEN_MIRROR_PASSWORD}")
                    self.assertIsNone(configure(settings))

                # Start from settings with an unrelated server and legacy JVNet mirror; switch to ops mirror.
                seeded = f"""<settings{namespace}>
                  <servers><server><id>sonatype-central</id><username>${{env.MAVEN_CENTRAL_USERNAME}}</username></server></servers>
                  <mirrors>
                    <mirror><id>central-for-jvnet-releases</id><url>https://repo.maven.apache.org/maven2</url><mirrorOf>jvnet-nexus-releases</mirrorOf></mirror>
                  </mirrors>
                </settings>""".encode()
                settings.write_bytes(seeded)
                with patch.dict(os.environ, _clean_env(SYNTHETIC_OPS_ENV), clear=True):
                    backup = configure(settings)
                    assert backup is not None
                    root = ET.parse(settings).getroot()
                    mirrors = root.findall("{*}mirrors/{*}mirror")
                    self.assertEqual([m.findtext("{*}id") for m in mirrors], [OPS_MIRROR_ID])
                    servers = root.findall("{*}servers/{*}server")
                    self.assertEqual([s.findtext("{*}id") for s in servers], ["sonatype-central", OPS_MIRROR_ID])

                # Update only the mirror URL while server stays unchanged.
                updated_env = dict(SYNTHETIC_OPS_ENV, MAVEN_MIRROR_URL="https://mirror2.example.test/central")
                with patch.dict(os.environ, _clean_env(updated_env), clear=True):
                    backup = configure(settings)
                    assert backup is not None
                    root = ET.parse(settings).getroot()
                    self.assertEqual(
                        root.findtext("{*}mirrors/{*}mirror/{*}url"), "https://mirror2.example.test/central"
                    )
                    self.assertEqual(
                        [s.findtext("{*}id") for s in root.findall("{*}servers/{*}server")],
                        ["sonatype-central", OPS_MIRROR_ID],
                    )

                # Update only the server (replacing plaintext credentials) while mirror stays unchanged.
                corrupted = settings.read_text().replace("${env.MAVEN_MIRROR_PASSWORD}", "leaked-value")
                settings.write_text(corrupted)
                with patch.dict(os.environ, _clean_env(updated_env), clear=True):
                    backup = configure(settings)
                    assert backup is not None
                    self.assertNotIn("leaked-value", settings.read_text())
                    self.assertIsNone(configure(settings))

                # Fall back cleanly when any env var is empty (fork PR behavior).
                for missing_var in MIRROR_ENV_VARS:
                    with self.subTest(missing_var=missing_var):
                        with patch.dict(os.environ, _clean_env(updated_env), clear=True):
                            configure(settings)
                        partial = dict(updated_env, **{missing_var: "   "})
                        with patch.dict(os.environ, _clean_env(partial), clear=True):
                            backup = configure(settings)
                            assert backup is not None
                            root = ET.parse(settings).getroot()
                            self.assertEqual(
                                [m.findtext("{*}id") for m in root.findall("{*}mirrors/{*}mirror")],
                                ["central-for-jvnet-releases"],
                            )
                            self.assertEqual(
                                [s.findtext("{*}id") for s in root.findall("{*}servers/{*}server")],
                                ["sonatype-central"],
                            )
                            self.assertIsNone(configure(settings))

    def test_invalid_and_write_failure(self) -> None:
        """Invalid URLs, invalid XML, and failed replacement leave the original settings intact."""
        with tempfile.TemporaryDirectory() as directory:
            settings = Path(directory) / "settings.xml"
            bad_url_env = dict(SYNTHETIC_OPS_ENV, MAVEN_MIRROR_URL="http://insecure.example.test/central")
            with patch.dict(os.environ, _clean_env(bad_url_env), clear=True):
                with self.assertRaisesRegex(ValueError, "https://"):
                    configure(settings)
                self.assertFalse(settings.exists())
            with patch.dict(os.environ, _clean_env(), clear=True):
                for content, error in (("<broken", ET.ParseError), ("<project/>", ValueError)):
                    settings.write_text(content)
                    with self.assertRaises(error):
                        configure(settings)
                    self.assertEqual(settings.read_text(), content)
                settings.write_text("<settings/>")
                with patch.object(Path, "replace", side_effect=OSError("test replacement failure")):
                    with self.assertRaises(OSError):
                        configure(settings)
                self.assertEqual(settings.read_text(), "<settings/>")
                self.assertEqual(list(settings.parent.glob(".settings.xml.*")), [])

    def test_cli(self) -> None:
        """The real CLI reports backup paths without exposing settings or mirror credentials."""
        with tempfile.TemporaryDirectory() as directory:
            settings = Path(directory) / "settings.xml"
            settings.write_text("<settings><servers/></settings>")
            command = [sys.executable, str(MIRROR.parents[1] / "scripts/configure_maven.py"), str(settings)]
            for first in (True, False):
                result = subprocess.run(command, env=_clean_env(), capture_output=True, text=True)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertIn("configured", result.stdout)
                self.assertEqual("Backup:" in result.stdout, first)
            result = subprocess.run(command, env=_clean_env(SYNTHETIC_OPS_ENV), capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("Backup:", result.stdout)
            self.assertNotIn("ci-password-example", result.stdout)
            self.assertNotIn("ci-password-example", settings.read_text())
