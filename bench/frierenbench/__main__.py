"""Command line: python3 -m frierenbench <command>."""

from __future__ import annotations

import argparse
from pathlib import Path

from . import agent, grading, proxy, runner, sandbox, tasks, validation


PROXY_PORT = 18917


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
    p = commands.add_parser("solve", help="run the built-in agent, through the proxy, on a task")
    p.add_argument("task")
    p.add_argument("--model", required=True, choices=sorted(proxy.PRICES))
    p.add_argument("--effort", default="high", choices=["low", "medium", "high", "xhigh"])
    p.add_argument("--trials", type=int, default=1)
    p.add_argument("--max-dollars", type=float, required=True, help="stop a trial once it has cost this much")
    p.add_argument("--proxy", default=f"http://127.0.0.1:{PROXY_PORT}")
    p.add_argument("--out", type=Path, default=tasks.BENCH / "runs")
    p = commands.add_parser("proxy", help="serve the OpenAI API locally with a hard budget")
    p.add_argument("--key-file", type=Path, required=True)
    p.add_argument("--budget", type=float, required=True, help="USD, counted over the whole ledger")
    p.add_argument("--ledger", type=Path, default=tasks.BENCH / "runs/ledger.jsonl")
    p.add_argument("--rpm", type=float, default=60, help="most requests per minute")
    p.add_argument("--port", type=int, default=PROXY_PORT)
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

    if args.command == "proxy":
        ledger = proxy.Ledger(args.ledger, args.budget)
        print(f"Listening on 127.0.0.1:{args.port}; ${ledger.spent:.2f} of ${ledger.budget:.2f} spent", flush=True)
        proxy.serve(ledger, args.key_file.read_text().strip(), args.port, proxy.Pacer(args.rpm)).serve_forever()

    sandbox.ensure_image()
    if args.command == "grade":
        grade = grading.grade(tasks.load(args.task), args.directory)
        print(grade.summary())
        for name in grade.missing + grade.broken:
            print(f"  not passed: {name}")
        return 0 if grade.reward else 1
    if args.command in ("run", "solve"):
        task = tasks.load(args.task)
        if args.command == "run":
            label, work = args.label, runner.command_agent(args.agent_cmd, args.timeout)
        else:
            label = f"{args.model}-{args.effort}"
            work = runner.built_in_agent(task, args.model, args.effort, agent.Limits(args.max_dollars), args.proxy)
        for _ in range(args.trials):
            result = runner.run_trial(task, label, args.out, work)
            print(f"reward {result['reward']}  feature tests {result['feature_passed']}/{result['feature_total']}"
                  f"  {result['outcome']}  ${result.get('cost_usd', 0):.2f}", flush=True)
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
