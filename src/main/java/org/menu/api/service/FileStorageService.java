package org.menu.api.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Writes accepted uploads to disk under names this class picks, within a fixed budget.
 *
 * <p>The name a client sent is never used to build a path. {@code FileValidationService} already
 * refuses anything that looks like one, but a target that is only safe because a check upstream
 * held is not much of a target to reason about: the storage name is safe by construction here as
 * well, and the original name survives only as a column on the row.
 *
 * <p><b>The budget.</b> A fuzzer that has learned to emit real image bytes will have every one of
 * its uploads accepted, and each acceptance is a file. At the size limit this API allows that is
 * tens of megabytes a second, and nothing would ever remove them: the delete paths all start from
 * a database row, and the database is in memory, so a restart turns every stored file into an
 * orphan no request can reach. So the store keeps at most {@code menu.pictures.max-files} files
 * and {@code menu.pictures.max-bytes} bytes, and drops the oldest to stay inside both.
 *
 * <p>Dropping the oldest rather than refusing the newest is deliberate. A refusal would depend on
 * how much a run had already uploaded, which would make two runs of the same fuzzer answer
 * differently to the same request — the one thing a measurement setup cannot afford. Eviction
 * leaves every documented status code exactly where it was. A row whose file has been evicted
 * still reads back fine, because nothing here ever serves those bytes: it is the same state the
 * twenty seeded pictures are already in.
 */
@Service
public class FileStorageService {

    private static final Logger log = LoggerFactory.getLogger(FileStorageService.class);

    /**
     * Names this class produces, and the only ones it will ever delete. A file that does not
     * match is left alone, so pointing {@code menu.pictures.path} at a directory that holds
     * something else cannot cost anything.
     */
    private static final Pattern OURS =
            Pattern.compile("\\d+_[0-9a-fA-F-]{36}_.*");

    private final Path root;
    private final int maxFiles;
    private final long maxBytes;

    /** Oldest first. Guarded by itself; uploads can arrive concurrently. */
    private final Deque<Stored> stored = new ArrayDeque<>();
    private long storedBytes;

    private record Stored(String name, long bytes) {
    }

    public FileStorageService(
            @Value("${menu.pictures.path:${java.io.tmpdir}/menu-api-pictures}") String picturesPath,
            @Value("${menu.pictures.max-files:200}") int maxFiles,
            @Value("${menu.pictures.max-bytes:67108864}") long maxBytes) {
        this.root = Paths.get(picturesPath).toAbsolutePath().normalize();
        this.maxFiles = maxFiles;
        this.maxBytes = maxBytes;
        adoptExisting();
    }

    /** Stores the part and answers with the name it was stored under. */
    public String store(MultipartFile file) {
        String storedName = storedName(file.getOriginalFilename());
        Path target = root.resolve(storedName).normalize();
        if (!target.startsWith(root)) {
            // Unreachable given storedName, and kept as the last line of defence rather than
            // as a branch anyone is expected to hit.
            throw new ForbiddenFieldException("refusing to write outside the pictures directory");
        }
        try {
            Files.createDirectories(root);
            try (var in = file.getInputStream()) {
                Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            // A disk that will not take the file is a server problem, not a client one: it
            // surfaces as a 500 and the application stays up.
            throw new UncheckedIOException(e);
        }
        record(storedName, file.getSize());
        return storedName;
    }

    /** Removes a stored file. A file that is already gone is not an error. */
    public void delete(String storedName) {
        if (storedName == null || storedName.isBlank()) {
            return;
        }
        Path target = root.resolve(storedName).normalize();
        if (!target.startsWith(root)) {
            return;
        }
        try {
            Files.deleteIfExists(target);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        forget(storedName);
    }

    public Path getRoot() {
        return root;
    }

    /** How many files the store is holding, and how many bytes. For tests and for the log. */
    public int getStoredCount() {
        synchronized (stored) {
            return stored.size();
        }
    }

    public long getStoredBytes() {
        synchronized (stored) {
            return storedBytes;
        }
    }

    /** Takes note of a new file, then drops the oldest until both limits hold again. */
    private void record(String name, long bytes) {
        List<String> evicted;
        synchronized (stored) {
            stored.addLast(new Stored(name, bytes));
            storedBytes += bytes;
            evicted = new java.util.ArrayList<>();
            // The file just written is never the one evicted: a single upload larger than the
            // whole budget would otherwise vanish before its row was even returned.
            while (stored.size() > 1 && (stored.size() > maxFiles || storedBytes > maxBytes)) {
                Stored oldest = stored.removeFirst();
                storedBytes -= oldest.bytes();
                evicted.add(oldest.name());
            }
        }
        for (String name1 : evicted) {
            try {
                Files.deleteIfExists(root.resolve(name1));
            } catch (IOException e) {
                // Losing the race to delete an evicted file costs nothing: the budget has
                // already been accounted for, and no request can reach those bytes.
                log.warn("could not evict {}", name1, e);
            }
        }
        if (!evicted.isEmpty()) {
            log.debug("evicted {} file(s) to stay within {} files / {} bytes",
                    evicted.size(), maxFiles, maxBytes);
        }
    }

    private void forget(String name) {
        synchronized (stored) {
            for (var it = stored.iterator(); it.hasNext(); ) {
                Stored candidate = it.next();
                if (candidate.name().equals(name)) {
                    it.remove();
                    storedBytes -= candidate.bytes();
                    return;
                }
            }
        }
    }

    /**
     * Counts whatever a previous run left behind, oldest first, so the budget covers it too.
     * Nothing is deleted here: the files simply join the queue and are evicted in their turn.
     */
    private void adoptExisting() {
        if (!Files.isDirectory(root)) {
            return;
        }
        try (var entries = Files.list(root)) {
            List<Path> previous = entries
                    .filter(Files::isRegularFile)
                    .filter(p -> OURS.matcher(p.getFileName().toString()).matches())
                    .sorted(Comparator.comparingLong(FileStorageService::lastModified))
                    .toList();
            for (Path path : previous) {
                record(path.getFileName().toString(), sizeOf(path));
            }
            if (!previous.isEmpty()) {
                log.info("adopted {} file(s) left in {} by an earlier run", previous.size(), root);
            }
        } catch (IOException e) {
            // A directory that cannot be listed is not a reason to refuse to start; the budget
            // then only covers what this run writes.
            log.warn("could not read {}", root, e);
        }
    }

    private static long lastModified(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    private static long sizeOf(Path path) {
        try {
            return Files.size(path);
        } catch (IOException e) {
            return 0L;
        }
    }

    /**
     * {@code {timestamp}_{uuid}_{sanitised original}}: unique, ordered, and traceable back to
     * what the client called it without ever letting the client choose where it lands.
     */
    private static String storedName(String originalName) {
        return System.currentTimeMillis() + "_" + UUID.randomUUID() + "_" + sanitise(originalName);
    }

    /** Keeps letters, digits, dot, dash and underscore. Everything else becomes an underscore. */
    private static String sanitise(String originalName) {
        if (originalName == null || originalName.isBlank()) {
            return "upload";
        }
        String cleaned = originalName.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]", "_");
        // A run of dots collapses to one. Nothing here is a path segment any more, so ".." is
        // already inert, but a stored name that cannot contain it at all is a property worth
        // being able to state plainly.
        cleaned = cleaned.replaceAll("\\.{2,}", ".");
        // Leading dots would otherwise make a hidden file.
        cleaned = cleaned.replaceAll("^\\.+", "");
        if (cleaned.isBlank()) {
            return "upload";
        }
        return cleaned.length() > 100 ? cleaned.substring(cleaned.length() - 100) : cleaned;
    }
}
