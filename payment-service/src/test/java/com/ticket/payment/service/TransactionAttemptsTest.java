package com.ticket.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.ticket.payment.domain.Payment;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.PlatformTransactionManager;

class TransactionAttemptsTest {

    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
    private final TransactionAttempts attempts = new TransactionAttempts(transactionManager);
    private final AtomicInteger calls = new AtomicInteger();

    @Test
    void returnsTheResultOfTheWork() {
        String result = attempts.run(() -> "done");

        assertThat(result).isEqualTo("done");
    }

    @Test
    void runsTheWorkOnceWhenThereIsNoConflict() {
        attempts.run(failingTimes(0, TransactionAttemptsTest::versionConflict));

        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void retriesAfterAVersionConflict() {
        String result = attempts.run(failingTimes(1, TransactionAttemptsTest::versionConflict));

        assertThat(result).isEqualTo("done");
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void succeedsOnTheThirdAttemptAfterTwoVersionConflicts() {
        String result = attempts.run(failingTimes(2, TransactionAttemptsTest::versionConflict));

        assertThat(result).isEqualTo("done");
        assertThat(calls.get()).isEqualTo(3);
    }

    @Test
    void throwsPaymentConflictExceptionAfterThreeVersionConflicts() {
        Supplier<String> work = failingTimes(3, TransactionAttemptsTest::versionConflict);

        assertThatThrownBy(() -> attempts.run(work))
            .isInstanceOf(PaymentConflictException.class)
            .hasMessage("The request conflicted with another transaction in all 3 attempts");
    }

    @Test
    void triesThreeTimesBeforeGivingUp() {
        Supplier<String> work = failingTimes(3, TransactionAttemptsTest::versionConflict);

        catchThrowable(() -> attempts.run(work));

        assertThat(calls.get()).isEqualTo(3);
    }

    @Test
    void startsANewTransactionForEachAttempt() {
        Supplier<String> work = failingTimes(3, TransactionAttemptsTest::versionConflict);

        catchThrowable(() -> attempts.run(work));

        verify(transactionManager, times(3)).getTransaction(any());
    }

    @Test
    void commitsOnlyTheSuccessfulAttempt() {
        attempts.run(failingTimes(2, TransactionAttemptsTest::versionConflict));

        verify(transactionManager, times(2)).rollback(any());
        verify(transactionManager, times(1)).commit(any());
    }

    @Test
    void doesNotRetryOtherExceptions() {
        Supplier<String> work = () -> {
            throw new IllegalStateException("boom");
        };

        assertThatThrownBy(() -> attempts.run(work))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("boom");
    }

    @Test
    void runsWorkThatFailsWithAnotherExceptionOnlyOnce() {
        Supplier<String> work = () -> {
            calls.incrementAndGet();
            throw new IllegalStateException("boom");
        };

        catchThrowable(() -> attempts.run(work));

        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void retriesAfterAUniqueKeyConflict() {
        String result = attempts.run(failingTimes(1, TransactionAttemptsTest::uniqueKeyConflict));

        assertThat(result).isEqualTo("done");
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void retriesAfterADuplicateKeyException() {
        String result = attempts.run(failingTimes(1, TransactionAttemptsTest::duplicateKey));

        assertThat(result).isEqualTo("done");
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void throwsPaymentConflictExceptionAfterThreeUniqueKeyConflicts() {
        Supplier<String> work = failingTimes(3, TransactionAttemptsTest::uniqueKeyConflict);

        assertThatThrownBy(() -> attempts.run(work))
            .isInstanceOf(PaymentConflictException.class)
            .hasCauseInstanceOf(DataIntegrityViolationException.class);
        assertThat(calls.get()).isEqualTo(3);
    }

    @Test
    void doesNotRetryAnotherIntegrityViolation() {
        Supplier<String> work = failingTimes(3, TransactionAttemptsTest::checkViolation);

        assertThatThrownBy(() -> attempts.run(work))
            .isInstanceOf(DataIntegrityViolationException.class)
            .hasMessage("check");
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void doesNotRetryAnIntegrityViolationWithoutASqlState() {
        Supplier<String> work = failingTimes(3, () -> new DataIntegrityViolationException("no cause"));

        assertThatThrownBy(() -> attempts.run(work)).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void retriesAMixOfConflicts() {
        Supplier<String> work = () -> {
            int call = calls.incrementAndGet();
            if (call == 1) {
                throw versionConflict();
            }
            if (call == 2) {
                throw uniqueKeyConflict();
            }
            return "done";
        };

        String result = attempts.run(work);

        assertThat(result).isEqualTo("done");
        assertThat(calls.get()).isEqualTo(3);
    }

    private Supplier<String> failingTimes(int failures, Supplier<RuntimeException> failure) {
        return () -> {
            if (calls.incrementAndGet() <= failures) {
                throw failure.get();
            }
            return "done";
        };
    }

    private static RuntimeException versionConflict() {
        return new ObjectOptimisticLockingFailureException(Payment.class, "payment");
    }

    private static RuntimeException uniqueKeyConflict() {
        return new DataIntegrityViolationException("unique", new SQLException("duplicate key", "23505"));
    }

    private static RuntimeException duplicateKey() {
        return new DuplicateKeyException("duplicate", new SQLException("duplicate key", "23505"));
    }

    private static RuntimeException checkViolation() {
        return new DataIntegrityViolationException("check", new SQLException("check violated", "23514"));
    }
}
