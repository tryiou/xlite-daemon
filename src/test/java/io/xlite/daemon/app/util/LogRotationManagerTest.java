package io.xlite.daemon.app.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Daily log discovery and retention.
 *
 * <p>{@link java.util.logging.FileHandler} appends a generation number when the pattern has no
 * {@code %g}, so the files on disk are {@code error-YYYY-MM-DD.log.0} and upward. The cleanup must
 * delete those, not only a plain {@code .log}, while leaving the handler's {@code .lck} file and
 * unrelated files alone.
 */
class LogRotationManagerTest {

    @TempDir Path tmp;

    @Test
    void deletesPlainAndRotatedDailyLogs() throws IOException {
        Path plain = create("error-2020-01-01.log");
        Path rotated = create("error-2020-01-01.log.0");
        Path last = create("error-2020-01-01.log.4");
        Path lock = create("error-2020-01-01.log.0.lck");
        Path unrelated = create("wallet.log");
        Path notADate = create("error-notadate.log");

        LogRotationManager manager = new LogRotationManager(tmp.toString(), 1);

        assertTrue(manager.rotateLogs(), "the rotation pass reports it ran");
        assertFalse(Files.exists(plain), "the plain daily log was deleted");
        assertFalse(Files.exists(rotated), "the first rotated log was deleted");
        assertFalse(Files.exists(last), "a higher rotated index was deleted too");
        assertTrue(Files.exists(lock), "a lock file is left alone");
        assertTrue(Files.exists(unrelated), "an unrelated log is left alone");
        assertTrue(Files.exists(notADate), "a name that is not a date is left alone");
    }

    @Test
    void listsPlainAndRotatedDailyLogsOnly() throws IOException {
        create("error-2020-01-01.log");
        create("error-2020-01-01.log.0");
        create("error-2020-01-01.log.0.lck");
        create("wallet.log");

        LogRotationManager manager = new LogRotationManager(tmp.toString(), 1);

        List<String> names =
                manager.listLogFiles().stream()
                        .map(LogRotationManager.LogFileInfo::getName)
                        .toList();

        assertEquals(
                List.of("error-2020-01-01.log", "error-2020-01-01.log.0"),
                names,
                "the lock file and the unrelated log are not listed");
    }

    private Path create(String name) throws IOException {
        Path file = tmp.resolve(name);
        Files.writeString(file, "x");
        return file;
    }
}
