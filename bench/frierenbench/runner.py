"""Runs any command-line coding agent on a task and keeps what it did."""

from __future__ import annotations

import json
import os
import subprocess
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable

from . import agent, grading, tasks


def make_workspace(task: tasks.Task, target: Path) -> None:
    """The start tree plus TASK.md, committed once so that an agent can use git to review its changes."""
    if target.exists() and any(target.iterdir()):
        raise SystemExit(f"{target} is not empty")
    tasks.build_start(task, target)
    (target / "TASK.md").write_text(task.instruction)
    identity = ["-c", "user.name=frierenbench", "-c", "user.email=bench@localhost", "-c", "commit.gpgsign=false"]
    for arguments in (["init", "-q"], ["add", "-A"], [*identity, "commit", "-q", "-m", "Start"]):
        subprocess.run(["git", *arguments], cwd=target, check=True)


def run_trial(task: tasks.Task, label: str, out: Path, work: Callable[[Path, Path], dict]) -> dict:
    """Lets ``work`` change a fresh workspace, then grades it. ``work`` gets the workspace and trial folders."""
    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S%f")
    trial = out / task.id / f"{label}-{stamp}"
    workspace = trial / "workspace"
    make_workspace(task, workspace)
    started = time.monotonic()
    details = work(workspace, trial)
    seconds = round(time.monotonic() - started, 1)
    subprocess.run(["git", "add", "-A"], cwd=workspace, check=True)
    diff = subprocess.run(["git", "diff", "--cached", "HEAD"], cwd=workspace, check=True, capture_output=True).stdout
    (trial / "changes.patch").write_bytes(diff)
    grade = grading.grade(task, workspace)
    (trial / "grading.log").write_text(grade.log)
    result = {
        "task": task.id, "agent": label, "started": stamp, "agent_seconds": seconds, **details,
        "reward": grade.reward, "feature_passed": grade.feature_passed, "feature_total": grade.feature_total,
        "failed_feature_tests": grade.missing, "regressions": grade.broken,
    }
    (trial / "result.json").write_text(json.dumps(result, indent=2) + "\n")
    return result


def command_agent(command: str, timeout_seconds: int) -> Callable[[Path, Path], dict]:
    """Any command-line agent, run on this machine with the user's own permissions."""
    def work(workspace: Path, trial: Path) -> dict:
        environment = os.environ | {"TASK_FILE": str(workspace.resolve() / "TASK.md")}
        with open(trial / "transcript.log", "wb") as transcript:
            try:
                exit_code = subprocess.run(command, shell=True, cwd=workspace, env=environment, stdout=transcript,
                                           stderr=subprocess.STDOUT, timeout=timeout_seconds).returncode
            except subprocess.TimeoutExpired:
                exit_code = None
        return {"outcome": "time limit" if exit_code is None else f"exit code {exit_code}"}
    return work


def built_in_agent(task: tasks.Task, model: str, effort: str, limits: agent.Limits,
                   base_url: str) -> Callable[[Path, Path], dict]:
    def work(workspace: Path, trial: Path) -> dict:
        send = agent.client(base_url, f"{task.id}/{trial.name}")
        with open(trial / "transcript.jsonl", "w") as transcript, agent.Container(workspace) as machine:
            def log(entry: dict) -> None:
                transcript.write(json.dumps(entry, ensure_ascii=False) + "\n")
                transcript.flush()
            result = agent.solve(machine, send, task.instruction, model, effort, limits, log)
            machine.copy_sources_back()
        return {"model": model, "effort": effort, **result}
    return work
