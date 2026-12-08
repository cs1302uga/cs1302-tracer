"""Configure Maven repository mirrors while preserving other user settings."""

import argparse
import os
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path

MIRROR = Path(__file__).resolve().parents[1] / ".mvn/jvnet-mirror.xml"
OPS_MIRROR_ID = "ops-maven-central"
OPS_MIRROR_NAME = "Curated Maven Central mirror"
OPS_MIRROR_OF = "central,jvnet-nexus-releases"
OPS_SERVER = {
    "id": OPS_MIRROR_ID,
    "username": "${env.MAVEN_MIRROR_USERNAME}",
    "password": "${env.MAVEN_MIRROR_PASSWORD}",
}


def _ops_mirror_url() -> str | None:
    """Return the validated HTTPS mirror URL when all three mirror env vars are non-empty."""
    url = os.environ.get("MAVEN_MIRROR_URL", "").strip()
    username = os.environ.get("MAVEN_MIRROR_USERNAME", "").strip()
    password = os.environ.get("MAVEN_MIRROR_PASSWORD", "").strip()
    if not (url and username and password):
        return None
    if not url.startswith("https://"):
        raise ValueError("MAVEN_MIRROR_URL must start with https://")
    return url


def _element_dict(element: ET.Element, namespace: str) -> dict[str, str | None]:
    """Return direct child tag-to-text pairs stripped of any XML namespace."""
    return {child.tag.removeprefix(namespace): child.text for child in element}


def configure(settings: Path) -> Path | None:
    """Merge the active mirror configuration atomically, returning an owner-only backup if changed."""
    source = ET.parse(MIRROR).getroot()
    jvnet_wanted = {child.tag: child.text for child in source}
    ops_url = _ops_mirror_url()

    original = settings.read_bytes() if settings.exists() else None
    parser = ET.XMLParser(target=ET.TreeBuilder(insert_comments=True))
    root = ET.fromstring(original, parser=parser) if original is not None else ET.Element("settings")
    namespace = root.tag.removesuffix("settings")
    if root.tag.rsplit("}", 1)[-1] != "settings":
        raise ValueError("Expected a Maven settings document")
    if namespace:
        ET.register_namespace("", namespace[1:-1])

    managed_ids = {OPS_MIRROR_ID, jvnet_wanted["id"]}
    managed_mirror_ofs = {OPS_MIRROR_OF, jvnet_wanted["mirrorOf"]}
    if ops_url is not None:
        wanted_mirror: dict[str, str | None] = {
            "id": OPS_MIRROR_ID,
            "name": OPS_MIRROR_NAME,
            "url": ops_url,
            "mirrorOf": OPS_MIRROR_OF,
        }
        wanted_server: dict[str, str] | None = OPS_SERVER
    else:
        wanted_mirror = jvnet_wanted
        wanted_server = None

    mirrors = root.find(f"{namespace}mirrors")
    mirror_matches = (
        []
        if mirrors is None
        else [
            mirror
            for mirror in mirrors
            if mirror.findtext(f"{namespace}id") in managed_ids
            or mirror.findtext(f"{namespace}mirrorOf") in managed_mirror_ofs
        ]
    )
    mirror_ok = len(mirror_matches) == 1 and _element_dict(mirror_matches[0], namespace) == wanted_mirror

    servers = root.find(f"{namespace}servers")
    server_matches = (
        [] if servers is None else [server for server in servers if server.findtext(f"{namespace}id") == OPS_MIRROR_ID]
    )
    if wanted_server is None:
        server_ok = len(server_matches) == 0
    else:
        server_ok = len(server_matches) == 1 and _element_dict(server_matches[0], namespace) == wanted_server

    if mirror_ok and server_ok:
        return None

    if not mirror_ok:
        if mirrors is None:
            mirrors = ET.SubElement(root, f"{namespace}mirrors")
        for mirror in mirror_matches:
            mirrors.remove(mirror)
        added_mirror = ET.SubElement(mirrors, f"{namespace}mirror")
        for key, value in wanted_mirror.items():
            ET.SubElement(added_mirror, f"{namespace}{key}").text = value

    if not server_ok:
        if servers is None:
            servers = ET.SubElement(root, f"{namespace}servers")
        for server in server_matches:
            servers.remove(server)
        if wanted_server is not None:
            added_server = ET.SubElement(servers, f"{namespace}server")
            for key, value in wanted_server.items():
                ET.SubElement(added_server, f"{namespace}{key}").text = value

    ET.indent(root)
    updated = ET.tostring(root, encoding="utf-8", xml_declaration=True)
    settings.parent.mkdir(parents=True, exist_ok=True)
    backup = None
    if original is not None:
        with tempfile.NamedTemporaryFile(
            prefix=f"{settings.name}.backup-", dir=settings.parent, delete=False
        ) as stream:
            stream.write(original)
            backup = Path(stream.name)
    with tempfile.NamedTemporaryFile(prefix=f".{settings.name}.", dir=settings.parent, delete=False) as stream:
        temporary = Path(stream.name)
        stream.write(updated)
    try:
        temporary.replace(settings)
    finally:
        temporary.unlink(missing_ok=True)
    return backup


def main() -> None:
    """Configure the default user settings or an explicit settings file."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("settings", nargs="?", type=Path, default=Path.home() / ".m2/settings.xml")
    args = parser.parse_args()
    backup = configure(args.settings)
    print("Maven mirror configured.")
    if backup is not None:
        print(f"Backup: {backup}")


if __name__ == "__main__":
    main()
