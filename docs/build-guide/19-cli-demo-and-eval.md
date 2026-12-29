# Step 19 - CLI, Demo Data and Evaluation

Packages: `dev.frierendb.agent.cli` (`Main`, `Repl`, `ResultPrinter`), `demo` (`DemoData`), `eval` (`EvalCase`, `EvalRunner`, `EvalReport`, `EvalVariants`, `ResultComparator`, `AnswerChecker`). Resources: `demo/university.sql`, `eval/university-questions.json`.

## Goal

A usable command-line tool, a sample dataset, and a repeatable way to measure whether an agent answers questions correctly.

## Part A: `Repl`

```java
public Repl(Database db, AnalystAgent agent, String agentUnavailableReason, PrintStream out)
public void run(BufferedReader in, boolean interactive)
```

- Reads lines; blank lines are skipped; `quit`, `exit`, `\q` end the session; end of input also ends it.
- Commands: `\help`, `\tables` (prints `name(col TYPE, ...)` per table), `ask <question>`, anything else is **SQL typed by the human** and runs through `db.execute` (full privileges).
- Output of SQL goes through `ResultPrinter.format`: column-aligned table, `NULL` shown for nulls, cells cut at 60 characters, footer `(N rows)` (+ `, truncated`). Writes print `N row(s) affected`.
- `ask` prints the trace lines (`[tool] run_query ok (3 ms) {"sql":"..."}`), a `Run stopped: <STATUS>` line if not answered, then the answer. With no agent configured it prints the configuration help instead.
- Errors: `FrierenException` → `Error: <message>`; any other `RuntimeException` → `Internal error: <class>: <message>`; the loop continues either way.
- `Repl` takes its streams as parameters so it is fully testable (no `System.in` in the class).

## Part B: `Main`

```
Usage: frierendb [--db <dir>] [--demo] [--eval] [--eval-out <file>]
```

- `--db` default `./frieren-data`; `--demo` loads the sample data if the database has no tables; `--eval` runs the evaluation (implies `--demo`); `--eval-out <file>` also saves each answer and every step as JSON lines.
- The model is configured from the environment:

| Variable | Meaning |
|---|---|
| `FRIEREN_LLM_MODEL` | required to enable `ask` |
| `FRIEREN_LLM_BASE_URL` | default `https://api.openai.com/v1`; for Ollama use `http://localhost:11434/v1` |
| `FRIEREN_LLM_API_KEY` | optional (omit for local servers) |
| `FRIEREN_LLM_API` | `chat` (default) or `responses`, which OpenAI's GPT-6 models need for tool calls |

- Without a model, SQL still works and `ask` explains how to configure one.
- Argument errors print a message to stderr and exit with status 2.
- Interactive prompt (`frieren> `) appears only when `System.console() != null`, so piping input works cleanly.

## Part C: Demo data

`DemoData.seedIfEmpty(db)` runs `/demo/university.sql` via `executeScript` **only if the database has no tables** and returns whether it did. The script (hand-written for this project) creates and fills:

| Table | Columns | Rows |
|---|---|---|
| `students` | `sid INT NOT NULL, name TEXT NOT NULL, major TEXT, gpa DOUBLE` | 20 (2 NULL GPAs, 1 NULL major) |
| `courses` | `cid INT NOT NULL, title TEXT NOT NULL, dept TEXT NOT NULL, credits INT NOT NULL` | 8 |
| `enrollments` | `sid INT NOT NULL, cid INT NOT NULL, term TEXT NOT NULL, grade DOUBLE` | 36 (2 NULL grades; 2 students never enrolled) |

The data was designed so every evaluation question has an unambiguous answer (for example, exactly one course has the most enrollments).

## Part D: Evaluation

### Question file

`eval/university-questions.json`: a list of `{ "question": "...", "goldSql": "..." }` (12 entries). The gold SQL is the definition of "correct".

### `EvalRunner(AnalystAgent, Database, List<Variant>).run(List<EvalCase>)`

For each case:

1. Run `goldSql` on the visible database and on every hidden variant. If it fails, the case fails with "reference query is broken".
2. `agent.ask(question)` on the visible database. If the status is not `ANSWERED`, fail with the status and text.
3. Take every entry of `run.successfulQueries()`; none means "answered without running a successful query" (fail). All of them are tried, because a sanity check after the right query is not a mistake.
4. A query passes if it returns the reference result on the visible database **and** on every variant (`ResultComparator`):
   - columns may be in any order, and up to 3 extra columns are allowed, but one choice of columns must work on all databases;
   - `INT` and `DOUBLE` compare by value to 4 decimals (so `10` equals `10.0`); SQL NULL differs from the text `NULL`;
   - rows must match including duplicates; their order matters only if the reference has `ORDER BY`.
5. The final text must state every value of the visible reference result (`AnswerChecker`). Numbers may be rounded to the decimals shown; quoted SQL is ignored.

### Hidden variants

`EvalVariants` builds two altered copies of the demo data from `eval/variants/*.sql`. `grown` adds rows that separate a correct query from one that fits by luck (a GPA of 3.87, a `Fall 2024` term, an `Intro to Genetics` course). `reshaped` deletes and changes rows. The agent never sees either.

Rules for a fair variant: keep the names and ids of existing rows, so a query that uses an id the agent looked up still works, and avoid ties, duplicate names and repeat enrollments, where two sensible queries would disagree.

`EvalReport.summary()` prints `PASS`/`FAIL` per question and a final `N/12 correct` line.

### What this does and does not prove

- It rejects hardcoded results and lucky filters: 13 such queries, all right on the visible data, are regression tests. So are 7 correct queries written differently from the reference.
- A query built from a hand-copied list of ids fails, even though its answer is right on the visible data. This is deliberate: the query does not answer the question in general.
- The answer check looks for the right values. It does not detect an extra wrong claim next to them.
- The tests validate the *harness* with scripted models. **They say nothing about a real LLM.** To measure one, run `--eval` with a configured model and record the model name, date and score.

## Build it

1. `ResultPrinter` first (pure function over `QueryResult`).
2. `Repl` with unit tests using `ByteArrayOutputStream` and a `StringReader`.
3. `DemoData` and the SQL file (verify with a test that seeding is idempotent).
4. `EvalRunner` etc., then the JSON file; add a test asserting every gold query runs and returns rows.
5. `Main` last.

## Pitfalls

- **Seed data should not depend on the CLI**: tests call `DemoData.seedIfEmpty` directly.
- **Ambiguous questions make evals meaningless**: ties in "top N" questions or NULL-handling ambiguity ("each major" - include the NULL group?) must be resolved in the question text (we wrote "Ignore students without a major").
- **Do not let `--eval` run on a database with other data**; the questions refer to the demo tables.
- **Never print the API key**; `Main` only passes it to `OpenAiCompatibleModel.Config`.
- A Markdown/README claim of accuracy must come from an actual `--eval` run, not from the scripted-model tests.

## Tests to write

`ReplTest` (7): aligned table output; human SQL may write and reports affected rows; errors are reported and the session continues; `\tables`; `ask` without a model explains configuration; `ask` shows the trace and answer; `\q` stops reading. `DemoDataTest` (1): seeds once and survives reopen. `EvalRunnerTest` (32): gold queries run; known facts; a perfect model scores 100%; a wrong guesser scores 0; every reference answer changes on some variant; shortcuts are rejected and equivalent queries accepted; a wrong final answer fails; a broken gold query is reported, not thrown. `AnswerCheckerTest` (16): exact integers, rounded decimals, whole-word names, number words, SQL ignored.

## Checkpoint

Run the CLI with `--demo`, type `SELECT COUNT(*) FROM students` (20), `\tables`, and `ask hello` (prints the configuration help if no model is set).

Commit: `feat: add interactive CLI, demo dataset and execution-accuracy evaluation harness`.
