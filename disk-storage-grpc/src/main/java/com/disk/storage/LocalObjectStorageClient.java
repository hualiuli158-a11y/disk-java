package com.disk.storage;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * 本地文件系统对象存储实现，用于无 C++ gRPC 节点时的本地开发和单元测试。
 */
public class LocalObjectStorageClient implements ObjectStorageClient {

    private final Path rootDir;

    public LocalObjectStorageClient(Path rootDir) throws IOException {
        this.rootDir = rootDir.toAbsolutePath().normalize();
        Files.createDirectories(this.rootDir);
    }

    private Path resolveSafePath(String key) throws IOException {
        if (key == null || key.isBlank() || key.contains("..")) {
            throw new IOException("Invalid storage key: " + key);
        }
        Path target = rootDir.resolve(key).normalize();
        if (!target.startsWith(rootDir)) {
            throw new IOException("Path traversal detected for key: " + key);
        }
        return target;
    }

    @Override
    public long put(String key, InputStream dataStream) throws IOException {
        Path target = resolveSafePath(key);
        Files.createDirectories(target.getParent());
        Path temp = Files.createTempFile(target.getParent(), ".upload-", ".tmp");
        try {
            long bytes = Files.copy(dataStream, temp, StandardCopyOption.REPLACE_EXISTING);
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return bytes;
        } catch (IOException e) {
            Files.deleteIfExists(temp);
            throw e;
        }
    }

    @Override
    public long get(String key, OutputStream targetStream) throws IOException {
        Path target = resolveSafePath(key);
        long bytes = Files.copy(target, targetStream);
        targetStream.flush();
        return bytes;
    }

    @Override
    public byte[] getRange(String key, long offset, int length) throws IOException {
        if (offset < 0 || length < 0) {
            throw new IllegalArgumentException("Negative offset or length");
        }
        if (length == 0) {
            return new byte[0];
        }
        Path target = resolveSafePath(key);
        try (var channel = Files.newByteChannel(target, java.nio.file.StandardOpenOption.READ)) {
            long size = channel.size();
            if (offset >= size) {
                return new byte[0];
            }
            int toRead = (int) Math.min(length, size - offset);
            channel.position(offset);
            java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(toRead);
            while (buf.hasRemaining()) {
                if (channel.read(buf) < 0) {
                    break;
                }
            }
            if (buf.position() == toRead) {
                return buf.array();
            }
            byte[] partial = new byte[buf.position()];
            buf.flip();
            buf.get(partial);
            return partial;
        }
    }

    @Override
    public void delete(String key) throws IOException {
        Path target = resolveSafePath(key);
        Files.deleteIfExists(target);
    }

    @Override
    public List<StoredObjectMeta> list(String prefix, String afterKey, int limit) throws IOException {
        String safePrefix = prefix == null ? "" : prefix;
        String safeAfter = afterKey == null ? "" : afterKey;
        int max = limit <= 0 ? 1000 : Math.min(limit, 1000);

        try (Stream<Path> stream = Files.walk(rootDir)) {
            return stream.filter(Files::isRegularFile)
                    .map(path -> {
                        String rel = rootDir.relativize(path).toString().replace('\\', '/');
                        try {
                            long size = Files.size(path);
                            long mtime = Files.getLastModifiedTime(path).toMillis();
                            return new StoredObjectMeta(rel, size, mtime);
                        } catch (IOException e) {
                            return null;
                        }
                    })
                    .filter(meta -> meta != null && meta.key().startsWith(safePrefix))
                    .filter(meta -> safeAfter.isEmpty() || meta.key().compareTo(safeAfter) > 0)
                    .sorted(Comparator.comparing(StoredObjectMeta::key))
                    .limit(max)
                    .toList();
        }
    }

    @Override
    public boolean isHealthy() {
        return Files.isDirectory(rootDir) && Files.isWritable(rootDir);
    }
}
