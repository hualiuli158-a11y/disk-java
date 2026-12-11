package com.disk.core.exception;

/**
 * 内部并发重试信号：
 * 当事务外预检命中已存在的 physical_files，但在进入短事务加 FOR UPDATE 锁前该物理行恰好被并发 GC 删除时抛出，
 * 驱动上层回退为重新写入全新物理对象Key，严禁复用已被标记异步清理的旧 storageKey。
 */
public class PhysicalObjectEvictedException extends RuntimeException {
    public PhysicalObjectEvictedException(String sha256) {
        super("Physical file evicted concurrently before lock acquisition: " + sha256);
    }
}
