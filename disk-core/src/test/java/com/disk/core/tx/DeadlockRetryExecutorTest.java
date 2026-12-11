package com.disk.core.tx;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DeadlockRetryExecutorTest {

    @Test
    void shouldRetryOnDeadlockAndSucceedWithinMaxAttempts() {
        TransactionTemplate txTemplate = mock(TransactionTemplate.class);
        when(txTemplate.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> cb = inv.getArgument(0);
            return cb.doInTransaction(mock(TransactionStatus.class));
        });

        DeadlockRetryExecutor executor = new DeadlockRetryExecutor(txTemplate);
        AtomicInteger attempts = new AtomicInteger(0);

        String result = executor.execute(() -> {
            if (attempts.incrementAndGet() < 3) {
                throw new DeadlockLoserDataAccessException("MySQL Error 1213 deadlock", null);
            }
            return "recovered";
        });

        assertThat(result).isEqualTo("recovered");
        assertThat(attempts.get()).isEqualTo(3);
    }

    @Test
    void shouldRethrowWhenDeadlockExhaustsMaxAttempts() {
        TransactionTemplate txTemplate = mock(TransactionTemplate.class);
        when(txTemplate.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> cb = inv.getArgument(0);
            return cb.doInTransaction(mock(TransactionStatus.class));
        });

        DeadlockRetryExecutor executor = new DeadlockRetryExecutor(txTemplate);
        AtomicInteger attempts = new AtomicInteger(0);

        assertThatThrownBy(() -> executor.execute(() -> {
            attempts.incrementAndGet();
            throw new DeadlockLoserDataAccessException("Persistent deadlock", null);
        })).isInstanceOf(DeadlockLoserDataAccessException.class);

        assertThat(attempts.get()).isEqualTo(DeadlockRetryExecutor.DEFAULT_MAX_ATTEMPTS);
    }
}
