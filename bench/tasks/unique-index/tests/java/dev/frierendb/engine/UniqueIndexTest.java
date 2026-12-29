package dev.frierendb.engine;

import static dev.frierendb.engine.TestDatabases.rows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.frierendb.engine.sql.SqlException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class UniqueIndexTest {

    /** A database written before unique indexes existed: table old(id, v) with duplicate ids and an index on id. */
    private static final Map<String, String> OLD_DATABASE = Map.of(
            "catalog.bin", "H4sIAAAAAAAA/3ML8nNmYGBgAmJGBub8nBQwhykzhYHZ0y8EKFjGwBLiGhHCCFbABlQQD5QDygMAoG3htjkAAAA=",
            "old.old_id.idx", "H4sIAAAAAAAA/+3IsQ3AIBADwAc2o0idgv1XSV4USGEDorvCln31e0SJNCO1AAAAAP6lRHvSWl91++vWAAAAwAletY"
                    + "onTgAgAAA=",
            "old.tbl", "H4sIAAAAAAAA/+3HsQ0AIAgAQdAeZlR3ZgIncAKxsHAEk7/ki5fq4UvMZxZiAgAAAAAAPlMyHc/1e3pqGwJeck4AEA"
                    + "AA");

    @TempDir
    Path root;

    private Path dir;
    private Database db;

    @BeforeEach
    void setUp() {
        dir = root.resolve("db");
        db = Database.open(dir, 16);
        db.executeScript("CREATE TABLE t (id INT, v TEXT); INSERT INTO t VALUES (1, 'a'), (2, 'b'), (3, 'c')");
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    private void unique() {
        db.execute("CREATE UNIQUE INDEX t_id ON t (id)");
    }

    private String table() {
        return rows(db, "SELECT id, v FROM t ORDER BY v, id").stream()
                .map(r -> r.get(0) + r.get(1)).collect(Collectors.joining(" "));
    }

    /** The statement must fail, name the index and leave the table as it was. */
    private void assertRejected(String sql) {
        String before = table();
        FrierenException e = assertThrows(FrierenException.class, () -> db.execute(sql), sql);
        assertTrue(e.getMessage().contains("t_id"), e.getMessage());
        assertEquals(before, table(), sql);
        assertIndexAgrees();
    }

    private void assertIndexAgrees() {
        for (int id = 0; id < 12; id++) {
            assertEquals(rows(db, "SELECT v FROM t WHERE id + 0 = " + id + " ORDER BY v"),
                    rows(db, "SELECT v FROM t WHERE id = " + id + " ORDER BY v"));
        }
    }

    @Test
    void duplicateInsertsAreRejected() {
        unique();
        assertRejected("INSERT INTO t VALUES (2, 'x')");
        assertRejected("INSERT INTO t VALUES (8, 'x'), (9, 'y'), (3, 'z')");
        assertRejected("INSERT INTO t VALUES (8, 'x'), (9, 'y'), (8, 'z')");
        db.execute("INSERT INTO t VALUES (4, 'd')");
        assertEquals("1a 2b 3c 4d", table());
    }

    @Test
    void nullsNeverConflict() {
        db.execute("INSERT INTO t VALUES (NULL, 'n'), (NULL, 'n')");
        unique();
        db.execute("INSERT INTO t VALUES (NULL, 'n'), (NULL, 'n')");
        db.execute("UPDATE t SET id = NULL WHERE id < 3");
        assertEquals("NULLa NULLb 3c NULLn NULLn NULLn NULLn", table());
    }

    @Test
    void updatesAreJudgedByTheirFinalState() {
        unique();
        db.execute("UPDATE t SET id = id + 1");
        assertEquals("2a 3b 4c", table());
        db.execute("UPDATE t SET id = id - 1");
        assertEquals("1a 2b 3c", table());
        db.execute("UPDATE t SET id = 4 - id");
        assertEquals("3a 2b 1c", table());
        db.execute("UPDATE t SET id = id");
        db.execute("UPDATE t SET v = 'z' WHERE id = 2");
        assertEquals("3a 1c 2z", table());
        assertIndexAgrees();
    }

    @Test
    void conflictingUpdatesAreRejected() {
        unique();
        assertRejected("UPDATE t SET id = 7");
        assertRejected("UPDATE t SET id = 3 WHERE v = 'a'");
        assertRejected("UPDATE t SET id = id + 1 WHERE id <= 2");
        db.execute("UPDATE t SET id = 7 WHERE v = 'a'");
        assertEquals("7a 2b 3c", table());
    }

    @Test
    void deletedKeysCanBeUsedAgain() {
        unique();
        db.execute("DELETE FROM t WHERE id = 2");
        db.execute("INSERT INTO t VALUES (2, 'again')");
        assertRejected("INSERT INTO t VALUES (2, 'more')");
    }

    @Test
    void aViolationLeavesTheTransactionOpen() {
        unique();
        db.execute("BEGIN");
        db.execute("INSERT INTO t VALUES (4, 'd')");
        assertRejected("INSERT INTO t VALUES (5, 'e'), (4, 'x')");
        assertRejected("UPDATE t SET id = 1 WHERE id > 1");
        assertTrue(db.inTransaction());
        db.execute("INSERT INTO t VALUES (5, 'e')");
        db.execute("COMMIT");
        assertEquals("1a 2b 3c 4d 5e", table());
    }

    @Test
    void rollbackFreesTheKeys() {
        unique();
        db.execute("BEGIN");
        db.execute("INSERT INTO t VALUES (4, 'd')");
        db.execute("DELETE FROM t WHERE id = 1");
        db.execute("ROLLBACK");
        db.execute("INSERT INTO t VALUES (4, 'x')");
        assertRejected("INSERT INTO t VALUES (1, 'x')");
    }

    @Test
    void creatingTheIndexOnDuplicatesFailsCleanly() throws IOException {
        db.execute("INSERT INTO t VALUES (3, 'dup')");
        FrierenException e = assertThrows(FrierenException.class, this::unique);
        assertTrue(e.getMessage().contains("t_id"), e.getMessage());
        assertTrue(db.tableIndexes("t").isEmpty());
        try (Stream<Path> files = Files.list(dir)) {
            assertEquals(List.of(), files.filter(f -> f.toString().endsWith(".idx")).toList());
        }
        db.execute("DELETE FROM t WHERE v = 'dup'");
        unique();
        assertRejected("INSERT INTO t VALUES (3, 'dup')");
    }

    @Test
    void theRuleSurvivesReopeningAndEndsWithTheIndex() {
        unique();
        db.execute("CREATE INDEX t_v ON t (v)");
        db.close();
        db = Database.open(dir, 16);
        assertRejected("INSERT INTO t VALUES (1, 'x')");
        db.execute("INSERT INTO t VALUES (4, 'a')");
        db.execute("DROP INDEX t_id");
        db.execute("INSERT INTO t VALUES (1, 'x')");
        db.close();
        db = Database.open(dir, 16);
        db.execute("INSERT INTO t VALUES (1, 'y')");
    }

    @Test
    void theRuleSurvivesACrash() throws IOException {
        unique();
        db.execute("INSERT INTO t VALUES (4, 'd')");
        db.execute("BEGIN");
        db.execute("INSERT INTO t VALUES (5, 'e')");
        Path copy = Files.createDirectory(root.resolve("copy"));
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : files.toList()) {
                Files.copy(file, copy.resolve(file.getFileName()));
            }
        }
        db.close();
        db = Database.open(copy, 16);
        assertEquals("1a 2b 3c 4d", table());
        assertRejected("INSERT INTO t VALUES (4, 'x')");
        db.execute("INSERT INTO t VALUES (5, 'x')");
    }

    @Test
    void oldDatabasesStillOpenWithOrdinaryIndexes() throws IOException {
        Path old = Files.createDirectory(root.resolve("old"));
        for (var file : OLD_DATABASE.entrySet()) {
            var bytes = new GZIPInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(file.getValue())));
            Files.write(old.resolve(file.getKey()), bytes.readAllBytes());
        }
        for (int round = 0; round < 2; round++) {
            try (Database upgraded = Database.open(old)) {
                assertEquals("old_id", upgraded.tableIndexes("old").get(0).name());
                upgraded.execute("INSERT INTO old VALUES (2, 'more')");
                assertEquals(List.of(List.of(String.valueOf(3 + round))),
                        rows(upgraded, "SELECT COUNT(*) FROM old WHERE id = 2"));
                upgraded.execute("CREATE INDEX IF NOT EXISTS old_v ON old (v)");
            }
        }
    }

    @Test
    void otherColumnTypesAndSeveralIndexesWork() {
        db.executeScript("CREATE TABLE m (d DOUBLE, s TEXT, b BOOLEAN); CREATE UNIQUE INDEX m_d ON m (d);"
                + "CREATE UNIQUE INDEX m_s ON m (s); CREATE UNIQUE INDEX m_b ON m (b); INSERT INTO m VALUES (1, 'x', true)");
        assertThrows(FrierenException.class, () -> db.execute("INSERT INTO m VALUES (1.0, 'y', false)"));
        assertThrows(FrierenException.class, () -> db.execute("INSERT INTO m VALUES (2, 'x', false)"));
        assertThrows(FrierenException.class, () -> db.execute("INSERT INTO m VALUES (2, 'y', true)"));
        db.execute("INSERT INTO m VALUES (2, 'X', false)");
        assertEquals("2", rows(db, "SELECT COUNT(*) FROM m").get(0).get(0));
    }

    @Test
    void queriesUseAUniqueIndex() {
        unique();
        assertTrue(rows(db, "EXPLAIN SELECT v FROM t WHERE id = 2").toString().contains("IndexScan t using t_id"));
        assertEquals(List.of(List.of("b")), rows(db, "SELECT v FROM t WHERE id = 2"));
    }

    @Test
    void uniqueIsNotReservedAndTheSyntaxIsStrict() {
        db.executeScript("CREATE TABLE unique (unique INT); INSERT INTO unique VALUES (1), (1);"
                + "CREATE INDEX unique ON unique (unique)");
        assertEquals(2, rows(db, "SELECT unique FROM unique WHERE unique = 1").size());
        db.execute("DROP TABLE unique");
        for (String sql : List.of("CREATE UNIQUE TABLE x (a INT)", "CREATE UNIQUE t_id ON t (id)", "CREATE UNIQUE",
                "CREATE UNIQUE INDEX i ON t (id, v)", "DROP UNIQUE INDEX i")) {
            assertThrows(SqlException.class, () -> db.execute(sql), sql);
        }
        unique();
        db.execute("CREATE UNIQUE INDEX IF NOT EXISTS t_id ON t (id)");
        assertThrows(FrierenException.class, this::unique);
        db.execute("CREATE INDEX t_v ON t (v)");
        db.execute("INSERT INTO t VALUES (9, 'a')");
        assertFalse(table().isEmpty());
    }

    /** Random statements against a model that applies the rule directly. */
    @Test
    void randomStatementsMatchAModel() {
        db.executeScript("CREATE TABLE r (id INT, k INT); CREATE UNIQUE INDEX r_k ON r (k)");
        Random random = new Random(11);
        Map<Integer, Integer> model = new TreeMap<>();
        int rejected = 0;
        for (int step = 0; step < 300; step++) {
            Map<Integer, Integer> next = new TreeMap<>(model);
            String sql;
            if (random.nextInt(3) > 0) {
                int from = step * 10;
                int count = 1 + random.nextInt(3);
                List<Integer> keys = IntStream.range(0, count).mapToObj(i -> random.nextInt(120)).toList();
                IntStream.range(0, count).forEach(i -> next.put(from + i, keys.get(i)));
                sql = "INSERT INTO r VALUES " + IntStream.range(0, count)
                        .mapToObj(i -> "(" + (from + i) + ", " + keys.get(i) + ")").collect(Collectors.joining(", "));
            } else {
                int low = random.nextInt(120);
                int shift = random.nextInt(5) - 2;
                next.replaceAll((id, k) -> k >= low && k < low + 30 ? k + shift : k);
                sql = "UPDATE r SET k = k + " + shift + " WHERE k >= " + low + " AND k < " + (low + 30);
            }
            if (next.values().stream().distinct().count() == next.size()) {
                db.execute(sql);
                model = next;
            } else {
                rejected++;
                assertThrows(FrierenException.class, () -> db.execute(sql), sql);
            }
        }
        assertTrue(rejected > 20 && model.size() > 20, "the workload must exercise both outcomes");
        assertEquals(model.entrySet().stream().map(e -> List.of("" + e.getKey(), "" + e.getValue())).toList(),
                rows(db, "SELECT id, k FROM r ORDER BY id"));
    }
}
