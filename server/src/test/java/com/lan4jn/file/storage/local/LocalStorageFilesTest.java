package com.lan4jn.file.storage.local;

import com.lan4jn.file.storage.StorageHealth;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class LocalStorageFilesTest {

    @TempDir Path root;

    @Test
    void healthCountsTemporaryFilesAndMultipartFilesButNotBlobsOrGcMarkers() throws IOException {
        LocalStorageFiles files = new LocalStorageFiles(root.toString(), 0);
        assertThat(files.health(true).stagingFileCount()).isZero();

        Path upload = Files.createDirectory(files.multipart.resolve(LocalStorageFiles.newId()));
        Files.write(files.stagedBlob(LocalStorageFiles.newId()), new byte[7]);
        Files.write(upload.resolve("part-000001.tmp"), new byte[23]);
        Files.createFile(upload.resolve("reservations"));
        Files.write(files.blobs.resolve("published.dat"), new byte[101]);
        Files.createFile(root.resolve("staging/gc/marker"));

        StorageHealth health = files.health(true);

        assertThat(health.healthy()).isTrue();
        assertThat(health.stagingFileCount()).isEqualTo(3);
        assertThat(health.stagingTotalBytes()).isEqualTo(30);
    }

    @Test
    void healthDoesNotFollowSymlinkedStagingEntries() throws IOException {
        LocalStorageFiles files = new LocalStorageFiles(root.toString(), 0);
        Path outside = Files.createDirectory(root.resolve("outside"));
        Path outsideFile = Files.write(outside.resolve("private-file"), new byte[91]);
        try {
            Files.createSymbolicLink(files.staging.resolve("linked-file"), outsideFile);
            Files.createSymbolicLink(files.multipart.resolve("linked-directory"), outside);
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            assumeTrue(false, "Symbolic links are not available in this environment");
        }
        Files.write(files.stagedBlob(LocalStorageFiles.newId()), new byte[5]);

        StorageHealth health = files.health(true);

        assertThat(health.stagingFileCount()).isOne();
        assertThat(health.stagingTotalBytes()).isEqualTo(5);
    }
}
