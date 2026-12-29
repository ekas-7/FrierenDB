package dev.frierendb.engine.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.frierendb.engine.storage.Wal.LogRecord;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Recovery from logs written by hand, so each rule is checked on its own. */
class RecoveryRulesTest {

    @TempDir
    Path root;

    private static byte[] page(int value) {
        byte[] bytes = new byte[PageFile.PAGE_SIZE];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }

    private Path database(List<Integer> pages, LogRecord... records) throws IOException {
        Path dir = Files.createTempDirectory(root, "db");
        write(dir, "t.tbl", pages);
        try (Wal wal = Wal.open(dir.resolve(Wal.FILE_NAME))) {
            for (LogRecord record : records) {
                wal.append(record);
            }
            wal.force();
        }
        return dir;
    }

    private static void write(Path dir, String name, List<Integer> pages) {
        try (PageFile file = PageFile.open(dir.resolve(name))) {
            for (int i = 0; i < pages.size(); i++) {
                file.write(i, page(pages.get(i)));
            }
        }
    }

    private static List<Integer> read(Path dir, String name) {
        try (PageFile file = PageFile.open(dir.resolve(name))) {
            return IntStream.range(0, file.pageCount()).mapToObj(i -> {
                byte[] bytes = file.read(i);
                assertEquals(bytes[0], bytes[PageFile.PAGE_SIZE - 1], "the whole page is restored");
                return (int) bytes[0];
            }).toList();
        }
    }

    private static LogRecord update(long tx, int pageId, Integer before, int after) {
        return LogRecord.update(tx, "t.tbl", pageId, before == null ? null : page(before), page(after));
    }

    @Test
    void anUnfinishedTransactionIsUndoneToWhereItStarted() throws IOException {
        Path dir = database(List.of(5, 9),
                update(1, 0, 1, 2), LogRecord.commit(1),
                update(2, 0, 2, 3), LogRecord.abort(2),
                update(3, 0, 2, 4), update(3, 0, 4, 5));

        assertEquals(new Recovery.Report(1, 1, 1, 2, false), Recovery.recover(dir));
        assertEquals(List.of(2, 9), read(dir, "t.tbl"));
        assertEquals(8, Files.size(dir.resolve(Wal.FILE_NAME)));
    }

    @Test
    void pagesOfAnAbortedTransactionAreLeftAlone() throws IOException {
        Path dir = database(List.of(7, 8), update(1, 0, 1, 2), update(1, 2, null, 3), LogRecord.abort(1));

        assertEquals(new Recovery.Report(0, 0, 0, 0, false), Recovery.recover(dir));
        assertEquals(List.of(7, 8), read(dir, "t.tbl"));
        assertEquals(8, Files.size(dir.resolve(Wal.FILE_NAME)), "the log is emptied even without work");
    }

    @Test
    void addedPagesAreCutOffEvenIfOnlySomeReachedTheFile() throws IOException {
        LogRecord[] log = {update(1, 1, null, 0), update(1, 1, null, 6), update(1, 2, null, 0), update(1, 3, null, 0),
            update(1, 0, 1, 4)};
        for (List<Integer> pages : List.of(List.of(4, 6, 0, 0), List.of(4, 6), List.of(1))) {
            Path dir = database(pages, log);
            assertEquals(5, Recovery.recover(dir).pagesUndone());
            assertEquals(List.of(1), read(dir, "t.tbl"));
        }
    }

    @Test
    void committedPagesBeyondTheEndOfTheFileAreRestored() throws IOException {
        Path dir = database(List.of(1), update(1, 1, null, 0), update(1, 2, null, 0), update(1, 2, null, 6),
                update(1, 1, null, 5), LogRecord.commit(1));

        assertEquals(4, Recovery.recover(dir).pagesRedone());
        assertEquals(List.of(1, 5, 6), read(dir, "t.tbl"));
    }

    @Test
    void severalFilesAreRecoveredTogether() throws IOException {
        Path dir = database(List.of(1), update(1, 0, 1, 2), LogRecord.update(1, "u.idx", 0, page(3), page(4)),
                LogRecord.update(1, "gone.tbl", 0, page(1), page(2)), LogRecord.commit(1),
                LogRecord.update(2, "u.idx", 0, page(4), page(5)));
        write(dir, "u.idx", List.of(5));

        assertEquals(1, Recovery.recover(dir).unfinishedTransactions());
        assertEquals(List.of(2), read(dir, "t.tbl"));
        assertEquals(List.of(4), read(dir, "u.idx"));
        assertFalse(Files.exists(dir.resolve("gone.tbl")));
    }

    @Test
    void anUnfinishedTransactionFollowedByATornRecordIsUndone() throws IOException {
        Path dir = database(List.of(3), update(1, 0, 1, 2), LogRecord.commit(1), update(2, 0, 2, 3), LogRecord.commit(2));
        Path log = dir.resolve(Wal.FILE_NAME);
        Files.write(log, Arrays.copyOf(Files.readAllBytes(log), (int) Files.size(log) - 1));

        assertEquals(new Recovery.Report(1, 1, 1, 1, true), Recovery.recover(dir));
        assertEquals(List.of(2), read(dir, "t.tbl"));
        assertFalse(Recovery.recover(dir).didWork());
    }

    @ParameterizedTest
    @ValueSource(strings = {"../victim.tbl", "sub/victim.tbl", "ABSOLUTE"})
    void filesOutsideTheDirectoryAreNeverTouched(String name) throws IOException {
        write(root, "victim.tbl", List.of(1));
        String target = name.equals("ABSOLUTE") ? root.resolve("victim.tbl").toString() : name;
        for (boolean committed : new boolean[] {true, false}) {
            LogRecord record = LogRecord.update(1, target, 0, page(8), page(9));
            Path dir = committed ? database(List.of(1), record, LogRecord.commit(1)) : database(List.of(1), record);
            Files.createDirectory(dir.resolve("sub"));
            write(dir.resolve("sub"), "victim.tbl", List.of(1));
            assertThrows(StorageException.class, () -> Recovery.recover(dir));
            assertEquals(List.of(1), read(root, "victim.tbl"));
            assertEquals(List.of(1), read(dir.resolve("sub"), "victim.tbl"));
        }
    }
}
