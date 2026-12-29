# FrierenBench

Repository-level coding tasks built from FrierenDB. An agent gets the engine's source, a written specification and a shell. Hidden tests decide whether its change works. No model acts as judge.

> **Status:** three tasks, validated as described below. **No coding agent has been run on them yet**, so nothing here says how hard they are for current models.

| Task | What the agent must do | What makes it easy to get wrong |
|---|---|---|
| `crash-recovery` | Rebuild recovery from the write-ahead log | Undo order, aborted transactions, pages added before the crash, hostile file names |
| `unique-index` | Add `CREATE UNIQUE INDEX` | `SET id = id + 1` must work, a violation must not end the transaction, old databases must still open |
| `subqueries` | Add `IN`, `EXISTS` and scalar subqueries, also correlated | `NOT IN` with NULL, correlation across two levels, limits inside subqueries |

## Use it

Needs Docker, Git and Python 3.11 or later (standard library only). The first run builds an image, which needs network; grading does not.

```bash
cd bench
python3 -m frierenbench list
python3 -m frierenbench workspace unique-index /tmp/work   # the starting repository, with TASK.md
python3 -m frierenbench grade unique-index /tmp/work       # reward 1 or 0, and which tests did not pass
python3 -m frierenbench validate                           # prove every task is fair
python3 -m unittest discover -s tests                      # test the harness, without Docker
```

To run an agent several times and keep its output, diff and grade under `runs/`:

```bash
python3 -m frierenbench run unique-index --label my-agent --trials 3 --agent-cmd 'my-agent --prompt-file "$TASK_FILE"'
```

The agent command runs on your machine with your permissions, and with network access if you have it. Only grading is isolated.

### The built-in agent

`solve` runs a small agent of its own: one OpenAI model with a shell and two file-editing tools. It works in a container without network, so it cannot look up the public solutions. The API key stays in a separate proxy, which records the cost of every request and refuses one that could pass the budget:

```bash
python3 -m frierenbench proxy --key-file ~/openai.key --budget 10 --rpm 3   # in one terminal
python3 -m frierenbench solve unique-index --model gpt-6.2-sol --trials 3 --max-dollars 1   # in another
```

Each trial saves `transcript.jsonl` (every message, tool call and result), `changes.patch`, `grading.log` and `result.json` with steps, tokens and cost. Prices are listed in `frierenbench/proxy.py`; costs are computed from them and are rounded upwards, so they can differ from the bill.

## How a submission is graded

1. A clean copy of the starting repository is built from pinned commit `6f12a94`.
2. Only `.java` files under `engine/src/main/java/dev/frierendb/` are copied from the submission. Edited tests, build files, resources, classes that shadow JUnit, and symbolic links are left behind.
3. The hidden tests are added and everything runs in a container without network.
4. The reward is 1 only if every hidden test **and** every existing test passes. A test that did not run counts as failed. The share of hidden tests passed is reported for analysis but earns nothing.

## How a task is validated

`validate` grades these submissions, and CI repeats it on every change:

| Submission | Must score |
|---|---|
| Reference solution | 1 |
| Untouched repository | 0 |
| Each control in `controls/` | 0 |

A control is the reference solution with one realistic mistake, for example an update check that works row by row, or a recovery that undoes changes oldest first. A control that scored 1 would mean the hidden tests have a hole.

## Files of a task

| File | Purpose |
|---|---|
| `instruction.md` | All the agent is told. Hidden tests may check only what it says |
| `setup.patch` | Optional: turns the pinned commit into the starting repository |
| `solution.patch` | Reference solution |
| `controls/*.patch` | Near misses, applied on top of the reference |
| `tests/java/` | Hidden tests |
| `tests/feature.txt`, `tests/regression.txt` | Tests that must start and stay passing, written by `validate --record` |

To add a task, write these files, run `validate --record <task>`, read the two lists, and add the task to the matrix in `.github/workflows/ci.yml`.

## Limits

- **Contamination.** This repository is public, including the solutions and hidden tests. An agent with network access could find them, and a future model may be trained on them. `crash-recovery` removes code that was already public.
- **Same process.** Submitted code runs in the same JVM as the tests, so code written to attack the test runner could forge a result. Read the diff of a surprising pass.
- One of the `subqueries` tests uses a 30-second limit to tell "runs once" from "runs 20,000 times".
- Three tasks in one codebase are too few to rank models.
