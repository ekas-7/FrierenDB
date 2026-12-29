"""Turns a test run into a reward."""

from __future__ import annotations

import tempfile
from dataclasses import dataclass
from pathlib import Path

from . import sandbox, tasks


@dataclass(frozen=True)
class Grade:
    reward: int
    feature_passed: int
    feature_total: int
    broken: tuple[str, ...]
    missing: tuple[str, ...]
    log: str

    def summary(self) -> str:
        text = f"reward {self.reward}  feature tests {self.feature_passed}/{self.feature_total}"
        return text + (f"  regressions {len(self.broken)}" if self.broken else "")


def score(run: sandbox.TestRun, feature_tests: list[str], regression_tests: list[str]) -> Grade:
    """Reward 1 needs every listed test to be reported as passed; a test that never ran counts as failed."""
    if not feature_tests or not regression_tests:
        raise ValueError("The task has no recorded test lists; run `validate --record` first")
    missing = tuple(t for t in feature_tests if t not in run.passed)
    broken = tuple(t for t in regression_tests if t not in run.passed)
    reward = int(not missing and not broken)
    return Grade(reward, len(feature_tests) - len(missing), len(feature_tests), broken, missing, run.log)


def run_submission(task: tasks.Task, submission: Path) -> sandbox.TestRun:
    with tempfile.TemporaryDirectory() as temp:
        tree = Path(temp) / "tree"
        tasks.build_graded(task, submission, tree)
        return sandbox.run_tests(tree, task.timeout_seconds)


def grade(task: tasks.Task, submission: Path) -> Grade:
    return score(run_submission(task, submission), task.test_names("feature"), task.test_names("regression"))
