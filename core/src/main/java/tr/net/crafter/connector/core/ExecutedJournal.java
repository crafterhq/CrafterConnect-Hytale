package tr.net.crafter.connector.core;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;

/**
 * Command ids this server already ran (protocol section 4.5). A redelivered command found here is acked again without
 * running it. Keeps the last {@link #CAPACITY} ids in a text file, one per line.
 */
public final class ExecutedJournal {
    public static final int CAPACITY = 2000;
    public static final String FILE_NAME = "executed-commands.txt";

    private final Path path;
    private final Object lock = new Object();
    private final Deque<String> order = new ArrayDeque<>();
    private final Set<String> ids = new HashSet<>();

    public ExecutedJournal(Path directory) {
        try {
            Files.createDirectories(directory);
            path = directory.resolve(FILE_NAME);
            if (!Files.exists(path)) return;
            for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                String id = line.strip();
                if (!id.isEmpty() && ids.add(id)) order.addLast(id);
            }
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        trim();
    }

    public boolean contains(String commandId) {
        synchronized (lock) {
            return ids.contains(commandId);
        }
    }

    public void add(String commandId) {
        synchronized (lock) {
            if (!ids.add(commandId)) return;
            order.addLast(commandId);
            trim();
            // Rewrite atomically: a crash never leaves a half-written journal. FileOutputStream (not an
            // interruptible channel) so stopping the delivery thread cannot abort the write.
            Path temp = path.resolveSibling(FILE_NAME + ".tmp");
            StringBuilder text = new StringBuilder();
            for (String id : order) text.append(id).append('\n');
            try {
                try (OutputStream out = new FileOutputStream(temp.toFile())) {
                    out.write(text.toString().getBytes(StandardCharsets.UTF_8));
                }
                try {
                    Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException atomicUnsupported) {
                    Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
    }

    private void trim() {
        while (order.size() > CAPACITY) ids.remove(order.removeFirst());
    }
}
