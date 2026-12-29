package dev.frierendb.engine;

import static dev.frierendb.engine.TestDatabases.render;
import static dev.frierendb.engine.TestDatabases.rows;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.frierendb.engine.exec.QueryLimitException;
import dev.frierendb.engine.exec.QueryOptions;
import dev.frierendb.engine.sql.SqlException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class SubqueryTest {

    @TempDir
    Path dir;

    private Database db;

    @BeforeEach
    void setUp() {
        db = TestDatabases.university(dir);
        db.executeScript("""
                CREATE TABLE n (x INT); INSERT INTO n VALUES (1), (2), (NULL);
                CREATE TABLE full_set (y INT); INSERT INTO full_set VALUES (1), (3);
                CREATE TABLE holed (y INT); INSERT INTO holed VALUES (1), (NULL);
                CREATE TABLE empty (y INT);
                """);
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    /** First column of the result, joined with commas. */
    private String column(String sql) {
        return rows(db, sql).stream().map(r -> r.get(0)).collect(Collectors.joining(","));
    }

    @Test
    void inFiltersByTheReturnedValues() {
        assertEquals("Ada,Bob,Cy", column("SELECT name FROM students WHERE sid IN "
                + "(SELECT sid FROM enrollments WHERE cid = 10) ORDER BY name"));
        assertEquals("Di,Eve,Fay", column("SELECT name FROM students WHERE sid NOT IN "
                + "(SELECT sid FROM enrollments WHERE cid = 10) ORDER BY name"));
    }

    @ParameterizedTest
    @CsvSource({
        "x IN (SELECT y FROM full_set), true, false, NULL",
        "x NOT IN (SELECT y FROM full_set), false, true, NULL",
        "x IN (SELECT y FROM holed), true, NULL, NULL",
        "x NOT IN (SELECT y FROM holed), false, NULL, NULL",
        "x IN (SELECT y FROM empty), false, false, false",
        "x NOT IN (SELECT y FROM empty), true, true, true",
        "NOT (x IN (SELECT y FROM empty)), true, true, true",
    })
    void membershipFollowsThreeValuedLogic(String expression, String one, String two, String nothing) {
        assertEquals(one, column("SELECT " + expression + " FROM n WHERE x = 1"));
        assertEquals(two, column("SELECT " + expression + " FROM n WHERE x = 2"));
        assertEquals(nothing, column("SELECT " + expression + " FROM n WHERE x IS NULL"));
    }

    @Test
    void existsIsNeverNull() {
        assertEquals("true,true,true", column("SELECT EXISTS (SELECT y FROM holed WHERE y IS NULL) FROM n"));
        assertEquals("false,false,false", column("SELECT EXISTS (SELECT * FROM empty) FROM n"));
        assertEquals("true,true,true", column("SELECT NOT EXISTS (SELECT * FROM empty) FROM n"));
    }

    @Test
    void aScalarSubqueryIsAValue() {
        assertEquals("Ada", column("SELECT name FROM students WHERE gpa = (SELECT MAX(gpa) FROM students)"));
        assertEquals("7", column("SELECT (SELECT COUNT(*) FROM students) + 1 FROM full_set LIMIT 1"));
        assertEquals("NULL", column("SELECT (SELECT y FROM empty) FROM full_set LIMIT 1"));
        assertEquals("true", column("SELECT (SELECT y FROM empty) IS NULL FROM full_set LIMIT 1"));
        assertEquals("1,2", column("SELECT x FROM n WHERE x IN ((SELECT MIN(y) FROM full_set), 2) ORDER BY x"));
    }

    @Test
    void correlatedSubqueriesSeeTheEnclosingRow() {
        assertEquals("Di,Fay", column("SELECT name FROM students s WHERE NOT EXISTS "
                + "(SELECT * FROM enrollments e WHERE e.sid = s.sid) ORDER BY name"));
        assertEquals("Ada 2,Bob 1,Cy 2,Di 0,Eve 1,Fay 0", rows(db, "SELECT name, "
                + "(SELECT COUNT(*) FROM enrollments e WHERE e.sid = s.sid) FROM students s ORDER BY name")
                .stream().map(r -> String.join(" ", r)).collect(Collectors.joining(",")));
        // Best of each major. NULL = NULL is not true, so Fay (no major) is not compared with herself.
        assertEquals("Ada,Cy,Eve", column("SELECT name FROM students s WHERE gpa = "
                + "(SELECT MAX(gpa) FROM students t WHERE t.major = s.major) ORDER BY name"));
    }

    @Test
    void correlationReachesThroughAnIntermediateQuery() {
        // The innermost query uses s from two levels up; the middle one uses no outer column itself.
        assertEquals("Ada,Bob", column("SELECT name FROM students s WHERE EXISTS (SELECT * FROM courses c "
                + "WHERE c.dept = 'CS' AND EXISTS (SELECT * FROM enrollments e "
                + "WHERE e.cid = c.cid AND e.sid = s.sid AND e.grade >= 3.0)) ORDER BY name"));
    }

    @Test
    void theInnermostNameWinsAndUnknownNamesFail() {
        // "sid" inside is the enrollments column, so this is true for every student.
        assertEquals("6", column("SELECT COUNT(*) FROM students WHERE EXISTS (SELECT * FROM enrollments WHERE sid = 5)"));
        // "major" exists only outside.
        assertEquals("Ada,Bob", column("SELECT name FROM students WHERE EXISTS "
                + "(SELECT * FROM courses WHERE dept = major AND title = 'Databases') ORDER BY name"));
        // An inner alias hides an outer one with the same name.
        assertEquals("6", column("SELECT COUNT(*) FROM students t WHERE EXISTS (SELECT * FROM courses t WHERE t.cid = 10)"));
        assertThrows(SqlException.class, () -> rows(db, "SELECT name FROM students t WHERE EXISTS (SELECT * FROM courses t WHERE t.gpa > 0)"));
        assertThrows(SqlException.class, () -> rows(db, "SELECT name FROM students WHERE EXISTS (SELECT nope FROM courses)"));
        assertThrows(SqlException.class, () -> rows(db, "SELECT c.title FROM students WHERE EXISTS (SELECT * FROM courses c)"));
    }

    @Test
    void subqueriesWorkInJoinConditionsAndOrderBy() {
        assertEquals("Ada,Cy", column("SELECT s.name FROM students s JOIN enrollments e ON e.sid = s.sid "
                + "AND e.cid = (SELECT cid FROM courses WHERE title = 'Algebra') ORDER BY s.name"));
        assertEquals("Ada,Bob,Cy,Di,Eve,Fay", column("SELECT s.name FROM students s LEFT JOIN enrollments e "
                + "ON e.sid = s.sid AND e.cid IN (SELECT y FROM empty) ORDER BY s.name"));
        assertEquals("Ada,Cy,Bob,Eve,Di,Fay", column("SELECT name FROM students s ORDER BY "
                + "(SELECT COUNT(*) FROM enrollments e WHERE e.sid = s.sid) DESC, name"));
    }

    @Test
    void groupedQueriesExposeTheirGroupColumnsOnly() {
        assertEquals("NULL 0,CS 1,Math 1", rows(db, "SELECT major, (SELECT COUNT(*) FROM courses c WHERE c.dept = s.major) "
                + "FROM students s GROUP BY major HAVING COUNT(*) > (SELECT COUNT(*) FROM courses c WHERE c.dept = s.major) "
                + "ORDER BY major").stream().map(r -> String.join(" ", r)).collect(Collectors.joining(",")));
        assertEquals("NULL,Art,CS,Math", column("SELECT major FROM students s GROUP BY major "
                + "ORDER BY (SELECT COUNT(*) FROM courses c WHERE c.dept = s.major), major"));
        assertThrows(SqlException.class, () -> rows(db, "SELECT major, (SELECT COUNT(*) FROM enrollments e "
                + "WHERE e.sid = s.sid) FROM students s GROUP BY major"));
    }

    @Test
    void aggregatesInsideASubqueryDoNotAggregateTheOuterQuery() {
        assertEquals(6, rows(db, "SELECT name, (SELECT AVG(gpa) FROM students) FROM students").size());
        assertEquals(3, rows(db, "SELECT * FROM students WHERE gpa > (SELECT AVG(gpa) FROM students)").size());
        assertThrows(SqlException.class, () -> rows(db, "SELECT name FROM students HAVING EXISTS (SELECT COUNT(*) FROM courses)"));
    }

    @Test
    void aSubqueryMayUseEveryClause() {
        assertEquals("Databases", column("SELECT title FROM courses WHERE cid = (SELECT e.cid FROM enrollments e "
                + "JOIN students s ON s.sid = e.sid WHERE s.gpa > 1 GROUP BY e.cid HAVING COUNT(*) >= 2 "
                + "ORDER BY COUNT(*) DESC, e.cid LIMIT 1)"));
        assertEquals("CS,Math", column("SELECT DISTINCT major FROM students WHERE major IN "
                + "(SELECT DISTINCT dept FROM courses ORDER BY dept LIMIT 3) AND major <> 'Art' ORDER BY major"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT * FROM students WHERE sid IN (SELECT sid, cid FROM enrollments)",
        "SELECT * FROM students WHERE sid IN (SELECT * FROM enrollments)",
        "SELECT (SELECT sid, cid FROM enrollments LIMIT 1) FROM students",
        "SELECT (SELECT sid FROM students) FROM courses",
        "SELECT * FROM students WHERE sid IN (SELECT sid FROM enrollments",
        "SELECT * FROM students WHERE EXISTS (sid)",
        "SELECT * FROM students WHERE sid IN (DELETE FROM enrollments)",
    })
    void misuseIsAnSqlException(String sql) {
        assertThrows(SqlException.class, () -> rows(db, sql));
    }

    @Test
    void aCorrelatedValueFailsOnlyIfSomeRowGetsTwoValues() {
        assertThrows(SqlException.class, () -> rows(db,
                "SELECT (SELECT e.cid FROM enrollments e WHERE e.sid = s.sid) FROM students s"));
        assertEquals("10,NULL,12,NULL", column("SELECT (SELECT e.cid FROM enrollments e WHERE e.sid = s.sid) "
                + "FROM students s WHERE sid IN (2, 4, 5, 6) ORDER BY sid"));
    }

    @Test
    void writesSeeTheDataFromBeforeTheStatement() {
        db.execute("UPDATE students SET gpa = (SELECT MAX(gpa) FROM students) - 1 WHERE gpa < (SELECT MAX(gpa) FROM students)");
        assertEquals("3.75,2.75,2.75,NULL,2.75,2.75", column("SELECT gpa FROM students ORDER BY sid"));
        db.execute("UPDATE enrollments SET grade = (SELECT s.gpa FROM students s WHERE s.sid = enrollments.sid) WHERE cid = 10");
        assertEquals("3.75,2.75,2.75", column("SELECT grade FROM enrollments WHERE cid = 10 ORDER BY sid"));
        db.execute("DELETE FROM n WHERE x < (SELECT MAX(x) FROM n)");
        assertEquals("NULL,2", column("SELECT x FROM n ORDER BY x"));
        assertEquals(2, db.execute("DELETE FROM students WHERE NOT EXISTS "
                + "(SELECT * FROM enrollments e WHERE e.sid = students.sid)").affectedRows());
    }

    @Test
    void theResultRowLimitDoesNotCutSubqueries() {
        var one = QueryOptions.bounded(1, Duration.ofSeconds(10));
        assertEquals(List.of(List.of("Fay")), render(db.query(
                "SELECT name FROM students WHERE sid IN (SELECT sid FROM students) AND sid = 6", one)));
        assertThrows(SqlException.class, () -> db.query("SELECT (SELECT sid FROM students) FROM courses", one));
    }

    private void numbers(String table, int count) {
        db.execute("CREATE TABLE " + table + " (k INT)");
        for (int from = 0; from < count; from += 5000) {
            db.execute("INSERT INTO " + table + " VALUES " + IntStream.range(from, Math.min(count, from + 5000))
                    .mapToObj(i -> "(" + i + ")").collect(Collectors.joining(",")));
        }
    }

    @Test
    void anIndependentSubqueryRunsOnce() {
        numbers("a", 20_000);
        numbers("b", 20_000);
        var limit = QueryOptions.bounded(10, Duration.ofSeconds(30));
        assertEquals(List.of(List.of("10000")), render(db.query(
                "SELECT COUNT(*) FROM a WHERE k > (SELECT AVG(k) FROM b)", limit)));
        assertEquals(List.of(List.of("20000")), render(db.query(
                "SELECT COUNT(*) FROM a WHERE NOT EXISTS (SELECT * FROM b WHERE k < 0)", limit)));
    }

    @Test
    void theTimeLimitCoversSubqueries() {
        numbers("a", 20_000);
        assertThrows(QueryLimitException.class, () -> db.query("SELECT COUNT(*) FROM a WHERE EXISTS "
                + "(SELECT * FROM a b WHERE b.k = a.k + 100000)", QueryOptions.bounded(10, Duration.ofMillis(300))));
    }

    @Test
    void theIntermediateRowLimitCoversSubqueries() {
        numbers("a", 2_000);
        var tight = new QueryOptions(10, Duration.ZERO, 500);
        assertThrows(QueryLimitException.class,
                () -> db.query("SELECT COUNT(*) FROM courses WHERE cid IN (SELECT k FROM a ORDER BY k)", tight));
    }

    @Test
    void explainPlansWithoutRunning() {
        assertFalse(rows(db, "EXPLAIN SELECT * FROM students s WHERE EXISTS "
                + "(SELECT * FROM enrollments e WHERE e.sid = s.sid)").isEmpty());
        // Running this one would fail: the subquery returns six rows.
        assertDoesNotThrow(() -> rows(db, "EXPLAIN SELECT * FROM courses WHERE cid = (SELECT sid FROM students)"));
        assertThrows(SqlException.class, () -> rows(db, "EXPLAIN SELECT * FROM courses WHERE cid IN (SELECT nope FROM students)"));
    }

    @Test
    void indexesDoNotChangeResults() {
        String sql = "SELECT name FROM students s WHERE sid = (SELECT MIN(sid) FROM enrollments WHERE cid = 11) "
                + "OR sid = 5 AND EXISTS (SELECT * FROM enrollments e WHERE e.sid = s.sid AND e.cid = 12) ORDER BY name";
        String correlated = "SELECT name FROM students s WHERE sid = "
                + "(SELECT MAX(e.sid) FROM enrollments e WHERE e.cid = 10 AND e.sid <= s.sid) ORDER BY name";
        String before = column(sql) + "|" + column(correlated);
        assertEquals("Ada,Eve|Ada,Bob,Cy", before);
        db.executeScript("CREATE INDEX i1 ON students (sid); CREATE INDEX i2 ON enrollments (sid); CREATE INDEX i3 ON enrollments (cid)");
        assertEquals(before, column(sql) + "|" + column(correlated));
    }

    /** Compares random data with a direct evaluation of the SQL definition of IN. */
    @Test
    void randomCorrelatedMembershipMatchesAnOracle() {
        Random random = new Random(7);
        db.executeScript("CREATE TABLE l (id INT, g INT, v INT); CREATE TABLE r (g INT, v INT)");
        List<Integer[]> left = new ArrayList<>();
        List<Integer[]> right = new ArrayList<>();
        for (int i = 0; i < 80; i++) {
            Integer[] a = {i, random.nextInt(5), random.nextInt(5) == 0 ? null : random.nextInt(6)};
            Integer[] b = {random.nextInt(4), random.nextInt(8) == 0 ? null : random.nextInt(6)};
            left.add(a);
            db.execute("INSERT INTO l VALUES (" + a[0] + ", " + a[1] + ", " + a[2] + ")");
            if (i % 4 == 0) {
                right.add(b);
                db.execute("INSERT INTO r VALUES (" + b[0] + ", " + b[1] + ")");
            }
        }
        List<String> expected = new ArrayList<>();
        for (Integer[] a : left) {
            Boolean in = false;
            for (Integer[] b : right) {
                if (b[0].equals(a[1])) {
                    if (a[2] != null && a[2].equals(b[1])) {
                        in = true;
                        break;
                    }
                    in = a[2] == null || b[1] == null ? null : in;
                }
            }
            expected.add(in == null ? "NULL" : String.valueOf(!in));
        }
        assertEquals(String.join(",", expected),
                column("SELECT v NOT IN (SELECT v FROM r WHERE r.g = l.g) FROM l ORDER BY id"));
    }
}
