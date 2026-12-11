package com.disk.storage;

import com.disk.storage.proto.DeleteRequest;
import com.disk.storage.proto.GetReply;
import com.disk.storage.proto.GetRequest;
import com.disk.storage.proto.ListReply;
import com.disk.storage.proto.ListRequest;
import com.disk.storage.proto.ObjectStorageGrpc;
import com.disk.storage.proto.PutReply;
import com.disk.storage.proto.PutRequest;
import com.google.protobuf.ByteString;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.StreamObserver;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 基于 gRPC-Java 的流式对象存储客户端，与线上 C++ storage/ 节点（objectstorage.v1.ObjectStorage）保持协议 100% 兼容。
 */
@Slf4j
public class GrpcObjectStorageClient implements ObjectStorageClient {

    private static final int CHUNK_SIZE = 64 * 1024; // 64 KiB，与 C++ / Go 端保持一致

    private final ManagedChannel channel;
    private final ObjectStorageGrpc.ObjectStorageBlockingStub blockingStub;
    private final ObjectStorageGrpc.ObjectStorageStub asyncStub;
    private final long timeoutSeconds;

    public GrpcObjectStorageClient(String host, int port, boolean tlsEnabled,
                                   String caCertPath, String clientCertPath, String clientKeyPath,
                                   long timeoutSeconds) throws IOException {
        this.timeoutSeconds = timeoutSeconds;
        if (tlsEnabled) {
            var sslBuilder = GrpcSslContexts.forClient();
            if (caCertPath != null && !caCertPath.isBlank()) {
                sslBuilder.trustManager(new File(caCertPath));
            }
            if (clientCertPath != null && !clientCertPath.isBlank()
                    && clientKeyPath != null && !clientKeyPath.isBlank()) {
                sslBuilder.keyManager(new File(clientCertPath), new File(clientKeyPath));
            }
            this.channel = NettyChannelBuilder.forAddress(host, port)
                    .sslContext(sslBuilder.build())
                    .build();
        } else {
            this.channel = ManagedChannelBuilder.forAddress(host, port)
                    .usePlaintext()
                    .build();
        }
        this.blockingStub = ObjectStorageGrpc.newBlockingStub(channel);
        this.asyncStub = ObjectStorageGrpc.newStub(channel);
    }

    @Override
    public long put(String key, InputStream dataStream) throws IOException {
        CountDownLatch finishLatch = new CountDownLatch(1);
        AtomicReference<PutReply> replyRef = new AtomicReference<>();
        AtomicReference<Throwable> errorRef = new AtomicReference<>();

        StreamObserver<PutRequest> requestObserver = asyncStub
                .withDeadlineAfter(timeoutSeconds, TimeUnit.SECONDS)
                .put(new StreamObserver<>() {
                    @Override
                    public void onNext(PutReply value) {
                        replyRef.set(value);
                    }

                    @Override
                    public void onError(Throwable t) {
                        errorRef.set(t);
                        finishLatch.countDown();
                    }

                    @Override
                    public void onCompleted() {
                        finishLatch.countDown();
                    }
                });

        try {
            // 协议约定：第一帧必须发送 key
            requestObserver.onNext(PutRequest.newBuilder().setKey(key).build());

            byte[] buffer = new byte[CHUNK_SIZE];
            int bytesRead;
            while ((bytesRead = dataStream.read(buffer)) != -1) {
                if (errorRef.get() != null) {
                    break;
                }
                requestObserver.onNext(PutRequest.newBuilder()
                        .setData(ByteString.copyFrom(buffer, 0, bytesRead))
                        .build());
            }
            requestObserver.onCompleted();
        } catch (Throwable t) {
            requestObserver.onError(t);
            throw new IOException("gRPC streaming put failed for key=" + key, t);
        }

        try {
            if (!finishLatch.await(timeoutSeconds, TimeUnit.SECONDS)) {
                throw new IOException("gRPC put timed out for key=" + key);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for gRPC put reply", e);
        }

        if (errorRef.get() != null) {
            throw new IOException("gRPC put returned error for key=" + key, errorRef.get());
        }
        PutReply reply = replyRef.get();
        return reply != null ? reply.getSize() : 0L;
    }

    @Override
    public long get(String key, OutputStream targetStream) throws IOException {
        Iterator<GetReply> iterator = blockingStub
                .withDeadlineAfter(timeoutSeconds, TimeUnit.SECONDS)
                .get(GetRequest.newBuilder().setKey(key).build());

        long totalWritten = 0L;
        while (iterator.hasNext()) {
            GetReply reply = iterator.next();
            if (reply.hasData()) {
                ByteString data = reply.getData();
                data.writeTo(targetStream);
                totalWritten += data.size();
            }
        }
        targetStream.flush();
        return totalWritten;
    }

    @Override
    public byte[] getRange(String key, long offset, int length) throws IOException {
        if (offset < 0 || length < 0) {
            throw new IllegalArgumentException("Negative offset or length");
        }
        if (length == 0) {
            return new byte[0];
        }
        java.io.ByteArrayOutputStream slice = new java.io.ByteArrayOutputStream(length);
        try (io.grpc.Context.CancellableContext ctx = io.grpc.Context.current().withCancellation()) {
            ctx.run(() -> {
                Iterator<GetReply> iterator = blockingStub
                        .withDeadlineAfter(timeoutSeconds, TimeUnit.SECONDS)
                        .get(GetRequest.newBuilder().setKey(key).build());
                long position = 0L;
                while (iterator.hasNext()) {
                    GetReply reply = iterator.next();
                    if (!reply.hasData()) {
                        continue;
                    }
                    ByteString data = reply.getData();
                    int chunkLen = data.size();
                    long chunkStart = position;
                    long chunkEnd = position + chunkLen;
                    position = chunkEnd;

                    long copyStart = Math.max(chunkStart, offset);
                    long copyEnd = Math.min(chunkEnd, offset + length);
                    if (copyStart < copyEnd) {
                        ByteString sub = data.substring((int) (copyStart - chunkStart), (int) (copyEnd - chunkStart));
                        slice.writeBytes(sub.toByteArray());
                    }
                    if (position >= offset + length) {
                        // 已读满目标切片区间，主动取消后续服务端流传输以节省带宽
                        ctx.cancel(null);
                        break;
                    }
                }
            });
        } catch (RuntimeException ex) {
            if (slice.size() < length) {
                throw new IOException("gRPC range read failed for key=" + key, ex);
            }
        }
        return slice.toByteArray();
    }

    @Override
    public void delete(String key) {
        blockingStub
                .withDeadlineAfter(timeoutSeconds, TimeUnit.SECONDS)
                .delete(DeleteRequest.newBuilder().setKey(key).build());
    }

    @Override
    public List<StoredObjectMeta> list(String prefix, String afterKey, int limit) {
        ListRequest request = ListRequest.newBuilder()
                .setPrefix(prefix == null ? "" : prefix)
                .setAfterKey(afterKey == null ? "" : afterKey)
                .setLimit(Math.max(0, Math.min(limit, 1000)))
                .build();

        Iterator<ListReply> iterator = blockingStub
                .withDeadlineAfter(timeoutSeconds, TimeUnit.SECONDS)
                .list(request);

        List<StoredObjectMeta> results = new ArrayList<>();
        while (iterator.hasNext()) {
            ListReply item = iterator.next();
            results.add(new StoredObjectMeta(item.getKey(), item.getSize(), item.getModifiedAtUnixMs()));
        }
        return results;
    }

    @Override
    public boolean isHealthy() {
        try {
            list("blobs", "", 1);
            return true;
        } catch (Exception e) {
            log.warn("gRPC object storage health check failed: {}", e.getMessage());
            return false;
        }
    }

    @Override
    public void close() {
        channel.shutdown();
        try {
            if (!channel.awaitTermination(5, TimeUnit.SECONDS)) {
                channel.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            channel.shutdownNow();
        }
    }
}
