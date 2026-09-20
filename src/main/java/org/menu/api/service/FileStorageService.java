package org.menu.api.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.UUID;

/**
 * Writes accepted uploads to disk under names this class picks.
 *
 * <p>The name a client sent is never used to build a path. {@code FileValidationService} already
 * refuses anything that looks like one, but a target that is only safe because a check upstream
 * held is not much of a target to reason about: the storage name is safe by construction here as
 * well, and the original name survives only as a column on the row.
 */
@Service
public class FileStorageService {

    private final Path root;

    public FileStorageService(@Value("${menu.pictures.path:./pictures}") String picturesPath) {
        this.root = Paths.get(picturesPath).toAbsolutePath().normalize();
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
    }

    public Path getRoot() {
        return root;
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
        // Leading dots would make a hidden file, and a bare run of dots names a directory.
        cleaned = cleaned.replaceAll("^\\.+", "");
        if (cleaned.isBlank()) {
            return "upload";
        }
        return cleaned.length() > 100 ? cleaned.substring(cleaned.length() - 100) : cleaned;
    }
}
