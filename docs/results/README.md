# Model results

Only measured runs are listed here. The transcripts hold every query, tool call and answer.

## SQL questions

| Date | Model | Score | Requests | Tokens in / out | Cost |
|---|---|---|---|---|---|
| 2026-12-29 | `gpt-6.2-sol`, default reasoning effort | **11/12** | 30 | 19,646 / 1,128 | about $0.06 |

One run of the 12 bundled questions, with the agent as committed in `250303e`, using `--eval --eval-out`. Requests were spaced about 21 seconds apart for a rate limit, so the times in the [transcript](transcripts/sql-gpt-6.2-sol-2026-12-29.jsonl) say nothing about the model's speed. The cost is computed from list prices and rounded upwards.

### The one failure is the scorer's, not the model's

Question: "Which course has the most enrollments?" The model answered "Intro to Databases", which is correct. Its only query used `ORDER BY enrollment_count DESC LIMIT 2`, so it also returned the runner-up. The scorer requires some query to return exactly the reference rows, and the extra row fails that.

The likely reason for `LIMIT 2` is a check for a tie, which is good practice, though the transcript does not state it. On "Which student has the highest GPA?" the model checked for ties too, but in a second query, and passed because the first one matched.

The score stays 11/12: changing a scorer after seeing a result, and then quoting the new number, would make the number meaningless. A later version could accept extra rows when the final answer names only the right one.

### What the run shows

- No wrong final answer in 12 questions, read by hand against the reference results.
- Before querying, the model called `describe_table` on 5 questions. No query failed, and no question needed more than 3 model calls.
- **The question set is too easy to tell strong models apart.** One run of 12 questions on one small dataset is a smoke test. Harder questions are needed before a score here means much.

## Coding tasks

No model has been run on the [FrierenBench](../../bench/README.md) tasks yet.
