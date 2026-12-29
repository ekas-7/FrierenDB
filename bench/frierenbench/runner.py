"""Runs any command-line coding agent on a task and keeps what it did."""

from __future__ import annotations

import json
import os
import subprocess
import time
from datetime import datetime, timezone
from pathlib import Path

from . import grading, tasks


def make_workspace(task: tasks.Task, target: Path) -> None:
    """The start tree plus TASK.md, committed once so that an agent can use git to review its changes."""
    if target.exists() and any(target.iterdir()):
        raise SystemExit(f"{target} is not empty")
    tasks.build_start(task, target)
    (target / "TASK.md").write_text(task.instruction)
    identity = ["-c", "user.name=frierenbench", "-c", "user.email=bench@localhost", "-c", "commit.gpgsign=false"]
    for arguments in (["init", "-q"], ["add", "-A"], [*identity, "commit", "-q", "-m", "Start"]):
        subprocess.run(["git", *arguments], cwd=target, check=True)


def run_trial(task: tasks.Task, command: str, label: str, out: Path, timeout_seconds: int) -> dict:
    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S%f")
    trial = out / task.id / f"{label}-{stamp}"
    workspace = trial / "workspace"
    make_workspace(task, workspace)
    environment = os.environ | {"TASK_FILE": str(workspace.resolve() / "TASK.md")}
    started = time.monotonic()
    with open(trial / "transcript.log", "wb") as transcript:
        try:
            exit_code = subprocess.run(command, shell=True, cwd=workspace, env=environment, stdout=transcript,
                                       stderr=subprocess.STDOUT, timeout=timeout_seconds).returncode
        except subprocess.TimeoutExpired:
            exit_code = None
    seconds = round(time.monotonic() - started, 1)
    subprocess.run(["git", "add", "-A"], cwd=workspace, check=True)
    diff = subprocess.run(["git", "diff", "--cached", "HEAD"], cwd=workspace, check=True, capture_output=True).stdout
    (trial / "changes.patch").write_bytes(diff)
    grade = grading.grade(task, workspace)
    (trial / "grading.log").write_text(grade.log)
    result = {
        "task": task.id, "agent": label, "started": stamp, "agent_seconds": seconds,
        "agent_exit_code": exit_code, "agent_timed_out": exit_code is None, "reward": grade.reward,
        "feature_passed": grade.feature_passed, "feature_total": grade.feature_total,
        "failed_feature_tests": grade.missing, "regressions": grade.broken,
    }
    (trial / "result.json").write_text(json.dumps(result, indent=2) + "\n")
    return result
