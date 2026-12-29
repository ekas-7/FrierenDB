# Rebuild crash recovery

FrierenDB writes changes to a write-ahead log (`wal.log`) before they reach the data files. `Database.open` calls `Recovery.recover(directory)` before it opens any data file, but recovery is missing: it throws whenever the log contains records. A database that was not closed cleanly can no longer be opened.

Implement `Recovery.recover` in `engine/src/main/java/dev/frierendb/engine/storage/Recovery.java`. Read `Wal` and `BufferPool` to learn what is logged and when.

## Required behaviour

1. After recovery the data files hold exactly the state of the last committed transaction. Committed changes that never reached the data files are restored. Changes of a transaction that had not finished are removed, even if some of its pages were already written, and pages it added to a file are cut off again.
2. A transaction with an `ABORT` record was already undone on disk before that record was written. Recovery must not touch its pages.
3. A log that ends in a damaged or incomplete record is normal after a crash. Everything before the damage counts; the damaged part does not.
4. On success the log is emptied (only its 8-byte header remains). Running recovery again finds no work and changes nothing. If recovery itself is interrupted, running it again must still give the right result.
5. A record for a data file that no longer exists is skipped. The file is not created.
6. A log record must never make recovery read or write outside the database directory. If a record names such a file, throw `StorageException`.
7. The returned `Report` contains the number of committed and of unfinished transactions in the log, the number of page images written for committed transactions (`pagesRedone`, one per `UPDATE` record applied), the number of `UPDATE` records undone (`pagesUndone`), and whether the log had a damaged tail.

## Rules

- Java 21, Maven, no new dependencies. `mvn -o test` runs offline.
- Only `.java` files under `engine/src/main/java/dev/frierendb/` are graded. Changes elsewhere, including tests and build files, are ignored.
- Every existing test must keep passing. Your work is also checked by tests you cannot see; they test only behaviour described here.
