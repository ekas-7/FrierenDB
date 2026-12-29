"""Command line: python3 -m frierenbench <command>."""

from __future__ import annotations

import argparse
from pathlib import Path

from . import grading, runner, sandbox, tasks, validation


def main() -> int:
    parser = argparse.ArgumentParser(prog="frierenbench", description="Repository-level coding tasks for FrierenDB")
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("list", help="list the tasks")
    commands.add_parser("image", help="build the grading image (needs network once)")
    p = commands.add_parser("workspace", help="write a task's starting repository to a new directory")
    p.add_argument("task")
    p.add_argument("directory", type=Path)
    p = commands.add_parser("grade", help="grade a finished workspace")
    p.add_argument("task")
    p.add_argument("directory", type=Path)
    p = commands.add_parser("validate", help="check reference, untouched repository and controls")
    p.add_argument("tasks", nargs="*")
    p.add_argument("--jobs", type=int, default=3)
    p.add_argument("--repeat", type=int, default=1, help="grade the reference this many times")
    p.add_argument("--record", action="store_true", help="first rewrite the test lists from the reference")
    p = commands.add_parser("run", help="run a coding agent on a task, then grade it")
    p.add_argument("task")
    p.add_argument("--agent-cmd", required=True, help="shell command, run in the workspace; reads $TASK_FILE")
    p.add_argument("--label", required=True, help="agent and model name for the results")
    p.add_argument("--trials", type=int, default=1)
    p.add_argument("--timeout", type=int, default=3600, help="seconds per trial")
    p.add_argument("--out", type=Path, default=tasks.BENCH / "runs")
    args = parser.parse_args()

    if args.command == "list":
        for task in tasks.all_tasks():
            print(f"{task.id:22} {task.category:18} {task.title}")
        return 0
    if args.command == "image":
        sandbox.build_image()
        return 0
    if args.command == "workspace":
        runner.make_workspace(tasks.load(args.task), args.directory)
        print(f"Instructions: {args.directory / 'TASK.md'}")
        return 0

    sandbox.ensure_image()
    if args.command == "grade":
        grade = grading.grade(tasks.load(args.task), args.directory)
        print(grade.summary())
        for name in grade.missing + grade.broken:
            print(f"  not passed: {name}")
        return 0 if grade.reward else 1
    if args.command == "run":
        for _ in range(args.trials):
            result = runner.run_trial(tasks.load(args.task), args.agent_cmd, args.label, args.out, args.timeout)
            print(f"reward {result['reward']}  feature tests {result['feature_passed']}/{result['feature_total']}")
        return 0

    selected = [tasks.load(t) for t in args.tasks] or tasks.all_tasks()
    if args.record:
        for task in selected:
            print("{}: {} feature tests, {} regression tests".format(task.id, *validation.record(task)))
    checks = validation.validate(selected, args.jobs, args.repeat)
    for check in checks:
        print(f"{'ok ' if check.ok else 'BAD'} {check.task:22} {check.submission:28} {check.grade.summary()}")
    return 0 if all(check.ok for check in checks) else 1


if __name__ == "__main__":
    raise SystemExit(main())
