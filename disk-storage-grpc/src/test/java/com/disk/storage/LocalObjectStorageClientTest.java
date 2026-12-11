package com.disk.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class LocalObjectStorageClientTest {

    @Test
    void shouldPutGetListAndDeleteObject(@TempDir Path tempDir) throws Exception {
        try (LocalObjectStorageClient client = new LocalObjectStorageClient(tempDir)) {
            byte[] payload = "hello-disk-java-storage".getBytes(StandardCharsets.UTF_8);

            long written = client.put("blobs/a/file1.bin", new ByteArrayInputStream(payload));
            assertThat(written).isEqualTo(payload.length);

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            long read = client.get("blobs/a/file1.bin", out);
            assertThat(read).isEqualTo(payload.length);
            assertThat(out.toByteArray()).isEqualTo(payload);

            byte[] slice = client.getRange("blobs/a/file1.bin", 6, 9);
            assertThat(new String(slice, StandardCharsets.UTF_8)).isEqualTo("disk-java");

            List<ObjectStorageClient.StoredObjectMeta> listed = client.list("blobs/", "", 10);
            assertThat(listed).hasSize(1);
            assertThat(listed.get(0).key()).isEqualTo("blobs/a/file1.bin");

            client.delete("blobs/a/file1.bin");
            assertThat(client.list("blobs/", "", 10)).isEmpty();
        }
    }
}
