package org.menu.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.menu.api.service.FileStorageService;
import org.springframework.mock.web.MockMultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The storage budget, exercised directly rather than over HTTP: what is being checked is that a
 * long run cannot fill a disk, and driving that through the API would mean thousands of requests
 * to prove a property of twenty lines.
 */
class FileStorageServiceTest {

    private static MockMultipartFile file(String name, int bytes) {
        return new MockMultipartFile("file", name, "image/png", new byte[bytes]);
    }

    private static List<Path> contents(Path dir) throws IOException {
        try (var entries = Files.list(dir)) {
            return entries.toList();
        }
    }

    @Test
    @DisplayName("past the file count the oldest go, and the newest stays")
    void evictsByCount(@TempDir Path dir) throws Exception {
        FileStorageService storage = new FileStorageService(dir.toString(), 3, Long.MAX_VALUE);

        String first = storage.store(file("a.png", 10));
        storage.store(file("b.png", 10));
        storage.store(file("c.png", 10));
        String fourth = storage.store(file("d.png", 10));

        assertThat(storage.getStoredCount()).isEqualTo(3);
        assertThat(contents(dir)).hasSize(3);
        assertThat(dir.resolve(first)).doesNotExist();
        assertThat(dir.resolve(fourth)).exists();
    }

    @Test
    @DisplayName("past the byte budget the oldest go too")
    void evictsByBytes(@TempDir Path dir) throws Exception {
        FileStorageService storage = new FileStorageService(dir.toString(), 1000, 250);

        storage.store(file("a.png", 100));
        storage.store(file("b.png", 100));
        storage.store(file("c.png", 100));

        assertThat(storage.getStoredBytes()).isLessThanOrEqualTo(250);
        assertThat(contents(dir)).hasSize(2);
    }

    @Test
    @DisplayName("a single upload larger than the whole budget is still kept")
    void keepsTheNewestWhateverItsSize(@TempDir Path dir) throws Exception {
        FileStorageService storage = new FileStorageService(dir.toString(), 10, 100);

        String only = storage.store(file("huge.png", 5_000));

        // Otherwise the row handed back to the client would point at a file already gone.
        assertThat(dir.resolve(only)).exists();
        assertThat(storage.getStoredCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("deleting a file gives its room back")
    void deleteFreesBudget(@TempDir Path dir) throws Exception {
        FileStorageService storage = new FileStorageService(dir.toString(), 2, Long.MAX_VALUE);

        String first = storage.store(file("a.png", 10));
        storage.delete(first);
        assertThat(storage.getStoredCount()).isZero();

        storage.store(file("b.png", 10));
        String third = storage.store(file("c.png", 10));

        assertThat(storage.getStoredCount()).isEqualTo(2);
        assertThat(dir.resolve(third)).exists();
    }

    @Test
    @DisplayName("files left by an earlier run count against the budget")
    void adoptsWhatWasLeftBehind(@TempDir Path dir) throws Exception {
        FileStorageService earlier = new FileStorageService(dir.toString(), 100, Long.MAX_VALUE);
        earlier.store(file("a.png", 10));
        earlier.store(file("b.png", 10));
        earlier.store(file("c.png", 10));
        assertThat(contents(dir)).hasSize(3);

        // A restart: the database is gone, so nothing will ever ask for these again.
        FileStorageService restarted = new FileStorageService(dir.toString(), 2, Long.MAX_VALUE);
        assertThat(restarted.getStoredCount()).isEqualTo(2);

        restarted.store(file("d.png", 10));
        assertThat(contents(dir)).hasSize(2);
    }

    @Test
    @DisplayName("a file this class did not write is never touched")
    void leavesStrangersAlone(@TempDir Path dir) throws Exception {
        Path stranger = Files.writeString(dir.resolve("important-notes.txt"), "not ours");

        FileStorageService storage = new FileStorageService(dir.toString(), 1, Long.MAX_VALUE);
        storage.store(file("a.png", 10));
        storage.store(file("b.png", 10));
        storage.store(file("c.png", 10));

        assertThat(stranger).exists();
        assertThat(storage.getStoredCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("the stored name never carries anything the client chose about the path")
    void storedNameIsSafe(@TempDir Path dir) throws Exception {
        FileStorageService storage = new FileStorageService(dir.toString(), 10, Long.MAX_VALUE);

        String name = storage.store(file("../../etc/passwd.png", 10));

        assertThat(name).doesNotContain("..").doesNotContain("/").doesNotContain("\\");
        assertThat(dir.resolve(name).normalize().getParent()).isEqualTo(dir);
    }
}
