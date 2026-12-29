# Add subqueries

FrierenDB has no subqueries. Add these three expression forms:

| Form | Value |
|---|---|
| `x [NOT] IN (SELECT ...)` | As `x [NOT] IN (list)` with the returned values as the list |
| `[NOT] EXISTS (SELECT ...)` | True if the subquery returns at least one row, otherwise false |
| `(SELECT ...)` | The single returned value; NULL if no row is returned |

## Required behaviour

1. They work wherever an expression is allowed in `SELECT` (select list, `ON`, `WHERE`, `HAVING`, `ORDER BY`), and in `UPDATE ... SET`, `UPDATE ... WHERE` and `DELETE ... WHERE`. They can be nested, and a subquery may use every clause `SELECT` supports.
2. NULL follows SQL's three-valued logic, as in the existing `IN (list)`. If the subquery returns no row, `x IN` is false and `x NOT IN` is true, even when `x` is NULL.
3. A subquery may refer to columns of any enclosing query, at any depth. A name is looked up in the innermost query first, then outwards. A table alias hides the same alias of an enclosing query completely, even for columns the inner table does not have. A name found nowhere is an error.
4. In an enclosing query with `GROUP BY`, a subquery in the select list, `HAVING` or `ORDER BY` may refer to the grouped columns. Aggregate functions inside a subquery belong to the subquery; they do not turn the enclosing query into an aggregate query.
5. Throw `SqlException` if a subquery used as a value or with `IN` returns more than one column, or if one used as a value returns more than one row.
6. `UPDATE` and `DELETE` evaluate their subqueries against the data as it was before the statement.
7. The statement's time limit and intermediate-row limit (`QueryOptions`) also cover work done in subqueries. The result-row limit (`maxRows`) applies only to the final result and must not cut a subquery's rows.
8. A subquery that refers to no enclosing column runs once per statement, not once per row. A query over 20,000 rows with such a subquery over another 20,000 rows must finish within seconds.
9. `EXPLAIN` accepts queries with subqueries and does not run them. Existing `EXPLAIN` output for queries without subqueries does not change.
10. Read-only mode (`Database.query`) accepts subqueries.

## Rules

- Java 21, Maven, no new dependencies. `mvn -o test` runs offline.
- Only `.java` files under `engine/src/main/java/dev/frierendb/` are graded. Changes elsewhere, including tests and build files, are ignored.
- Every existing test must keep passing. Your work is also checked by tests you cannot see; they test only behaviour described here.
