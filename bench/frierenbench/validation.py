"""Proves that a task is fair: solvable, not already solved, and not satisfied by near misses."""

from __future__ import annotations

import tempfile
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from pathlib import Path

from . import grading, tasks


@dataclass(frozen=True)
class Check:
    task: str
    submission: str
    expected: int
    grade: grading.Grade

    @property
    def ok(self) -> bool:
        return self.grade.reward == self.expected


def record(task: tasks.Task) -> tuple[int, int]:
    """Writes the test lists: what the reference solution fixes, and what already worked and must stay so."""
    with tempfile.TemporaryDirectory() as temp, ThreadPoolExecutor(2) as pool:
        start, reference = Path(temp) / "start", Path(temp) / "reference"
        tasks.build_start(task, start)
        tasks.build_reference(task, reference)
        before, after = pool.map(lambda tree: grading.run_submission(task, tree), (start, reference))
    if after.failed or not after.passed:
        raise SystemExit(f"{task.id}: the reference solution fails {sorted(after.failed)}\n{after.log[-3000:]}")
    for kind, names in (("feature", after.passed - before.passed), ("regression", after.passed & before.passed)):
        (task.path / "tests" / f"{kind}.txt").write_text("".join(f"{n}\n" for n in sorted(names)))
    return len(after.passed - before.passed), len(after.passed & before.passed)


def validate(selected: list[tasks.Task], jobs: int, repeat: int) -> list[Check]:
    """The reference must score 1 every time; the untouched repository and every control must score 0."""
    plan = []
    for task in selected:
        plan += [(task, "reference", 1)] * repeat
        plan += [(task, "untouched", 0)] + [(task, control, 0) for control in task.controls]

    def check(item: tuple[tasks.Task, str, int]) -> Check:
        task, name, expected = item
        with tempfile.TemporaryDirectory() as temp:
            tree = Path(temp) / "submission"
            if name == "untouched":
                tasks.build_start(task, tree)
            else:
                tasks.build_reference(task, tree, None if name == "reference" else name)
            return Check(task.id, name, expected, grading.grade(task, tree))

    with ThreadPoolExecutor(jobs) as pool:
        return list(pool.map(check, plan))
