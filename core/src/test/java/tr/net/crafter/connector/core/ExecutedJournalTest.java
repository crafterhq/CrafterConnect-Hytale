package tr.net.crafter.connector.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** C# ExecutedJournalTests. */
class ExecutedJournalTest {
    @TempDir
    Path root;

    private Path directory() {
        return root.resolve("data");
    }

    private Path journalPath() {
        return directory().resolve("executed-commands.txt");
    }

    @Test
    void creates_the_directory_and_starts_empty() {
        ExecutedJournal journal = new ExecutedJournal(directory());
        assertTrue(Files.isDirectory(directory()));
        assertFalse(journal.contains("cmd_1"));
    }

    @Test
    void remembers_ids_across_restarts() {
        ExecutedJournal journal = new ExecutedJournal(directory());
        journal.add("cmd_1");
        journal.add("cmd_2");

        ExecutedJournal reloaded = new ExecutedJournal(directory());
        assertTrue(reloaded.contains("cmd_1"));
        assertTrue(reloaded.contains("cmd_2"));
        assertFalse(reloaded.contains("cmd_3"));
    }

    @Test
    void ignores_duplicates_and_blank_lines() throws Exception {
        Files.createDirectories(directory());
        Files.write(journalPath(), List.of("cmd_1", "", "  cmd_2  ", "cmd_1"), StandardCharsets.UTF_8);
        ExecutedJournal journal = new ExecutedJournal(directory());
        journal.add("cmd_2");
        journal.add("cmd_3");
        assertEquals(List.of("cmd_1", "cmd_2", "cmd_3"), Files.readAllLines(journalPath(), StandardCharsets.UTF_8));
    }

    @Test
    void keeps_only_the_newest_ids_up_to_capacity() throws Exception {
        ExecutedJournal journal = new ExecutedJournal(directory());
        for (int i = 0; i < ExecutedJournal.CAPACITY + 5; i++) journal.add("cmd_" + i);

        assertFalse(journal.contains("cmd_0"));
        assertFalse(journal.contains("cmd_4"));
        assertTrue(journal.contains("cmd_5"));
        assertTrue(journal.contains("cmd_" + (ExecutedJournal.CAPACITY + 4)));
        assertEquals(ExecutedJournal.CAPACITY, Files.readAllLines(journalPath(), StandardCharsets.UTF_8).size());
        // The spec asks for at least the last 1000 ids
        assertTrue(ExecutedJournal.CAPACITY >= 1000);
    }

    @Test
    void trims_an_oversized_file_on_load() throws Exception {
        Files.createDirectories(directory());
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < ExecutedJournal.CAPACITY + 10; i++) lines.add("cmd_" + i);
        Files.write(journalPath(), lines, StandardCharsets.UTF_8);
        ExecutedJournal journal = new ExecutedJournal(directory());
        assertFalse(journal.contains("cmd_9"));
        assertTrue(journal.contains("cmd_10"));
    }

    @Test
    void writes_atomically_without_leaving_a_temp_file() {
        ExecutedJournal journal = new ExecutedJournal(directory());
        journal.add("cmd_1");
        assertTrue(Files.exists(journalPath()));
        assertFalse(Files.exists(directory().resolve("executed-commands.txt.tmp")));
    }

    @Test
    void an_interrupted_thread_still_writes_the_journal() {
        ExecutedJournal journal = new ExecutedJournal(directory());
        Thread.currentThread().interrupt();
        try {
            journal.add("cmd_1");
        } finally {
            Thread.interrupted(); // clear for the next test
        }
        assertTrue(new ExecutedJournal(directory()).contains("cmd_1"));
    }
}
