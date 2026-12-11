package com.disk.core.tx;

import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * 数据库死锁与悲观锁等待瞬态异常自动重试执行器：
 * 在 InnoDB RR 隔离级别下，FOR UPDATE 未命中行会加间隙锁（Gap Lock），高并发交叉更新或并发插入同一间隙可能触发
 * MySQL Error 1213 (DeadlockLoserDataAccessException) 或锁等待竞争 (CannotAcquireLockException)，二者均继承自 PessimisticLockingFailureException。
 * 在事务边界外捕获并以指数退避 + 随机抖动（15~80ms）自动开启新短事务重试，避免向用户直接暴露 500。
 */
@Slf4j
@Component
public class DeadlockRetryExecutor {

    public static final int DEFAULT_MAX_ATTEMPTS = 3;
    private static final long BASE_BACKOFF_MS = 15L;

    private final TransactionTemplate transactionTemplate;

    public DeadlockRetryExecutor(TransactionTemplate transactionTemplate) {
        this.transactionTemplate = transactionTemplate;
    }

    public <T> T execute(Supplier<T> transactionalAction) {
        int attempt = 0;
        while (true) {
            attempt++;
            try {
                return transactionTemplate.execute(status -> transactionalAction.get());
            } catch (PessimisticLockingFailureException ex) {
                if (attempt >= DEFAULT_MAX_ATTEMPTS) {
                    log.warn("DB deadlock/lock contention exhausted {} attempts", attempt, ex);
                    throw ex;
                }
                long sleepMs = (BASE_BACKOFF_MS << (attempt - 1)) + ThreadLocalRandom.current().nextLong(25L);
                log.info("Transient DB deadlock/lock contention (attempt {}/{}), retrying in {}ms: {}",
                        attempt, DEFAULT_MAX_ATTEMPTS, sleepMs, ex.getMessage());
                try {
                    Thread.sleep(sleepMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw ex;
                }
            }
        }
    }
}
