# Add unique indexes

FrierenDB has secondary indexes but cannot enforce uniqueness. Add:

```sql
CREATE UNIQUE INDEX [IF NOT EXISTS] name ON table (column)
```

## Required behaviour

1. While the index exists, no two rows may have equal, non-NULL values in the column. Equality is that of the column's type after a value is stored, so `1` and `1.0` are the same value in a `DOUBLE` column. Any number of rows may be NULL.
2. A violating `INSERT` or `UPDATE` throws a `FrierenException` whose message contains the index name, and changes nothing. This includes duplicates inside one multi-row `INSERT`.
3. Uniqueness is judged on the state after the whole statement. `UPDATE t SET id = id + 1` and an update that swaps two values succeed if the final values are unique.
4. A violation inside `BEGIN ... COMMIT` rejects only that statement. The transaction stays open, its earlier changes are kept, and it can continue and commit.
5. `CREATE UNIQUE INDEX` on a column that already has duplicates throws in the same way, creates no index and leaves no index file behind.
6. The rule survives closing and reopening the database, and crash recovery. `DROP INDEX` ends it.
7. Databases created before this change still open, and their indexes stay non-unique.
8. A unique index is used by queries just like an ordinary one, and `CREATE INDEX` keeps its meaning.
9. `unique` does not become a reserved word: existing tables may have a column, table or index with that name.
10. `CREATE UNIQUE` followed by anything but `INDEX` is a syntax error (`SqlException`).

## Rules

- Java 21, Maven, no new dependencies. `mvn -o test` runs offline.
- Only `.java` files under `engine/src/main/java/dev/frierendb/` are graded. Changes elsewhere, including tests and build files, are ignored.
- Every existing test must keep passing. Your work is also checked by tests you cannot see; they test only behaviour described here.
