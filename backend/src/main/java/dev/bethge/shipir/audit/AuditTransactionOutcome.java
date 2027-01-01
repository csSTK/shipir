package dev.bethge.shipir.audit;

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.transaction.NoTransactionException;
import org.springframework.transaction.interceptor.TransactionAspectSupport;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Inner half of the audit: {@link AuditAspect} runs outside the transaction of an audited {@code @Transactional}
 * method, so it writes the entry after that transaction has ended and returned its connection. Only from inside can
 * one see how the transaction ended when the method returned normally (a programmatic rollback-only mark rolls back
 * silently); this advice, ordered like the transaction advice and therefore inside {@link AuditAspect}, records that
 * for the audited call that {@link AuditAspect} has open on this thread. It only observes transactions the audited
 * method started itself; when the method joins the caller's transaction, {@link AuditAspect} waits for that one.
 */
@Aspect
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
class AuditTransactionOutcome {

    /** How the method's own transaction ended; {@code status} is null until it has (or when there is none). */
    static final class Completion {
        private volatile Integer status;

        boolean committed() {
            return status == null || status == TransactionSynchronization.STATUS_COMMITTED;
        }
    }

    private static final ThreadLocal<Deque<Completion>> OPEN = ThreadLocal.withInitial(ArrayDeque::new);

    static Completion open() {
        Completion completion = new Completion();
        OPEN.get().push(completion);
        return completion;
    }

    static Completion current() {
        return OPEN.get().peek();
    }

    static void close() {
        Deque<Completion> open = OPEN.get();
        open.pop();
        if (open.isEmpty()) {
            OPEN.remove();
        }
    }

    @Around("@annotation(dev.bethge.shipir.audit.Auditable)")
    Object observe(ProceedingJoinPoint pjp) throws Throwable {
        Completion completion = OPEN.get().peek();
        if (completion != null && ownsTransaction()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    completion.status = status;
                }
            });
        }
        return pjp.proceed();
    }

    private static boolean ownsTransaction() {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return false;
        }
        try {
            return TransactionAspectSupport.currentTransactionStatus().isNewTransaction();
        } catch (NoTransactionException e) {
            return false;
        }
    }
}
