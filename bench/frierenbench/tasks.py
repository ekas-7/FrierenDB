"""Task definitions and the source trees built from them."""

from __future__ import annotations

import os
import shutil
import subprocess
import tarfile
import tomllib
from dataclasses import dataclass
from io import BytesIO
from pathlib import Path

BENCH = Path(__file__).resolve().parent.parent
REPO = BENCH.parent
TASKS = BENCH / "tasks"

# Every task starts from this commit, so later changes to the engine cannot change a task.
BASE_COMMIT = "6f12a94"

# The only part of a submission that is graded. Tests, build files and resources are ours.
GRADED_SOURCES = Path("engine/src/main/java/dev/frierendb")


@dataclass(frozen=True)
class Task:
    id: str
    title: str
    category: str
    timeout_seconds: int
    path: Path

    @property
    def instruction(self) -> str:
        return (self.path / "instruction.md").read_text()

    @property
    def controls(self) -> dict[str, Path]:
        """Plausible but wrong solutions, each a patch on top of the reference solution."""
        return {p.stem: p for p in sorted((self.path / "controls").glob("*.patch"))}

    def test_names(self, kind: str) -> list[str]:
        file = self.path / "tests" / f"{kind}.txt"
        return file.read_text().split("\n")[:-1] if file.exists() else []


def load(task_id: str) -> Task:
    path = TASKS / task_id
    if not (path / "task.toml").exists():
        raise SystemExit(f"No such task: {task_id}")
    meta = tomllib.loads((path / "task.toml").read_text())
    return Task(task_id, meta["title"], meta["category"], meta["timeout_seconds"], path)


def all_tasks() -> list[Task]:
    return [load(p.parent.name) for p in sorted(TASKS.glob("*/task.toml"))]


def export_base(target: Path) -> None:
    """Writes the Maven project at the base commit into ``target``, without docs or git history."""
    archive = subprocess.run(
        ["git", "-C", str(REPO), "archive", f"{BASE_COMMIT}:frierendb"], check=True, capture_output=True
    ).stdout
    target.mkdir(parents=True, exist_ok=True)
    with tarfile.open(fileobj=BytesIO(archive)) as tar:
        tar.extractall(target, filter="data")


def apply_patch(tree: Path, patch: Path) -> None:
    # Without a ceiling, git would find an enclosing repository and silently skip the paths.
    env = os.environ | {"GIT_CEILING_DIRECTORIES": str(tree.resolve().parent)}
    subprocess.run(["git", "apply", "--whitespace=nowarn", str(patch.resolve())], cwd=tree, env=env, check=True)


def build_start(task: Task, target: Path) -> None:
    """The repository exactly as the agent receives it."""
    export_base(target)
    setup = task.path / "setup.patch"
    if setup.exists():
        apply_patch(target, setup)


def build_reference(task: Task, target: Path, control: str | None = None) -> None:
    build_start(task, target)
    apply_patch(target, task.path / "solution.patch")
    if control is not None:
        apply_patch(target, task.controls[control])


def build_graded(task: Task, submission: Path, target: Path) -> None:
    """A clean start tree with the submitted engine sources and the hidden tests put in."""
    build_start(task, target)
    destination = target / GRADED_SOURCES
    shutil.rmtree(destination)
    copy_sources(submission / GRADED_SOURCES, destination)
    shutil.copytree(task.path / "tests" / "java", target / "engine/src/test/java", dirs_exist_ok=True)


def copy_sources(source: Path, destination: Path) -> None:
    """Copies regular .java files only; a link could smuggle in files from outside the submission."""
    destination.mkdir(parents=True)
    if source.is_symlink():
        return
    for directory, subdirectories, files in os.walk(source, followlinks=False):
        here = Path(directory)
        subdirectories[:] = [d for d in subdirectories if not (here / d).is_symlink()]
        for name in files:
            file = here / name
            if file.suffix == ".java" and not file.is_symlink():
                copy = destination / file.relative_to(source)
                copy.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(file, copy)
