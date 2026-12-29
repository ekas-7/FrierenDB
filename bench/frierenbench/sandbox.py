"""Runs a Maven tree's tests in a container without network access and returns the results."""

from __future__ import annotations

import subprocess
import tarfile
import tempfile
import uuid
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from io import BytesIO
from pathlib import Path

from . import tasks

IMAGE = f"frierenbench:{tasks.BASE_COMMIT}"

# The tree arrives on stdin and the reports leave on stdout, so nothing on the host is mounted.
SCRIPT = """
tar xf - || exit 90
mvn -B -o test -Dmaven.test.failure.ignore=true \
    -Djunit.jupiter.execution.timeout.default=60s >/tmp/build.log 2>&1
echo $? >/tmp/exit-code
mkdir /tmp/out && cp /tmp/build.log /tmp/exit-code /tmp/out/
for m in engine agent; do
    [ -d $m/target/surefire-reports ] && cp -r $m/target/surefire-reports /tmp/out/$m
done
tar cf - -C /tmp/out .
"""


@dataclass(frozen=True)
class TestRun:
    passed: frozenset[str]
    failed: frozenset[str]
    log: str
    timed_out: bool = False


def build_image() -> None:
    with tempfile.TemporaryDirectory() as context:
        tasks.export_base(Path(context))
        subprocess.run(
            ["docker", "build", "-t", IMAGE, "-f", str(tasks.BENCH / "docker/Dockerfile"), context], check=True
        )


def ensure_image() -> None:
    if subprocess.run(["docker", "image", "inspect", IMAGE], capture_output=True).returncode != 0:
        build_image()


def run_tests(tree: Path, timeout_seconds: int) -> TestRun:
    source = BytesIO()
    with tarfile.open(fileobj=source, mode="w") as tar:
        tar.add(tree, arcname=".")
    name = f"frierenbench-{uuid.uuid4().hex[:12]}"
    command = ["docker", "run", "--rm", "-i", "--name", name, "--network", "none",
               "--memory", "2g", "--cpus", "2", "--pids-limit", "512", IMAGE, "sh", "-c", SCRIPT]
    try:
        result = subprocess.run(command, input=source.getvalue(), capture_output=True, timeout=timeout_seconds)
    except subprocess.TimeoutExpired:
        subprocess.run(["docker", "kill", name], capture_output=True)
        return TestRun(frozenset(), frozenset(), f"timed out after {timeout_seconds} s", timed_out=True)
    if result.returncode != 0:
        raise RuntimeError(f"The sandbox failed: {result.stderr.decode(errors='replace')[-2000:]}")
    return parse_output(result.stdout)


def parse_output(archive: bytes) -> TestRun:
    passed, failed, log = set(), set(), ""
    with tarfile.open(fileobj=BytesIO(archive)) as tar:
        for member in tar.getmembers():
            if not member.isfile():
                continue
            content = tar.extractfile(member).read()
            if member.name.endswith("build.log"):
                log = content.decode(errors="replace")
            elif member.name.endswith(".xml"):
                for case in ET.fromstring(content).iter("testcase"):
                    ok = all(case.find(tag) is None for tag in ("failure", "error", "skipped"))
                    (passed if ok else failed).add(f"{case.get('classname')}.{case.get('name')}")
    return TestRun(frozenset(passed - failed), frozenset(failed), log)
