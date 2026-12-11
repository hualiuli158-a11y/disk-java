package com.disk.storage;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;

/**
 * 对象存储客户端抽象：
 * - 生产环境通过 GrpcObjectStorageClient 对接 C++ gRPC 存储节点
 * - 本地开发可通过 LocalObjectStorageClient 落盘，方便无 C++ 节点时独立调试
 */
public interface ObjectStorageClient extends AutoCloseable {

    record StoredObjectMeta(String key, long size, long modifiedAtUnixMs) {}

    /**
     * 流式写入对象，返回实际写入的字节数。
     */
    long put(String key, InputStream dataStream) throws IOException;

    /**
     * 流式读取对象并写入目标输出流，返回读取到的总字节数。
     */
    long get(String key, OutputStream targetStream) throws IOException;

    /**
     * 读取指定偏移区间 [offset, offset + length) 的字节切片（供秒传持有性挑战证明 PoP 与分段读取使用）。
     */
    default byte[] getRange(String key, long offset, int length) throws IOException {
        if (offset < 0 || length < 0) {
            throw new IllegalArgumentException("Negative offset or length");
        }
        if (length == 0) {
            return new byte[0];
        }
        java.io.ByteArrayOutputStream sliceBuffer = new java.io.ByteArrayOutputStream(length);
        get(key, new OutputStream() {
            private long position = 0;

            @Override
            public void write(int b) {
                if (position >= offset && sliceBuffer.size() < length) {
                    sliceBuffer.write(b);
                }
                position++;
            }

            @Override
            public void write(byte[] buf, int off, int len) {
                if (len <= 0) {
                    return;
                }
                long chunkStart = position;
                long chunkEnd = position + len;
                position = chunkEnd;
                long copyStart = Math.max(chunkStart, offset);
                long copyEnd = Math.min(chunkEnd, offset + length);
                if (copyStart < copyEnd) {
                    sliceBuffer.write(buf, off + (int) (copyStart - chunkStart), (int) (copyEnd - copyStart));
                }
            }
        });
        return sliceBuffer.toByteArray();
    }

    /**
     * 删除指定对象（幂等）。
     */
    void delete(String key) throws IOException;

    /**
     * 游标分页列举对象，供孤儿对象扫描任务使用。
     */
    List<StoredObjectMeta> list(String prefix, String afterKey, int limit) throws IOException;

    /**
     * 存储节点存活探活。
     */
    boolean isHealthy();

    @Override
    default void close() {}
}
