package edu.softwarelab.starter.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * Isolate periodic business scans from outbound delivery.
 *
 * <p>Four independent database-driven schedulers (Saga driver, transfer saga,
 * S5 inquiry and risk-deadline enforcement) share the {@code taskScheduler}
 * with a bounded four-thread pool: a single slow scan can no longer serialize
 * every other periodic job on a replica. Each outbox delivery path gets its
 * own scheduler so a blocking synchronous Kafka send (up to 12 s) cannot
 * starve S4 REST claim polling, and vice versa. This restores the scheduling
 * isolation lost when the global pool was reduced to one thread, without
 * letting every periodic scan run concurrently on every replica.
 */
@Configuration(proxyBeanMethods = false)
public class SchedulingConfiguration {

    @Bean(name = "taskScheduler")
    public ThreadPoolTaskScheduler taskScheduler() {
        return scheduler(4, "s3-scheduling-");
    }

    @Bean(name = "outboxTaskScheduler")
    public ThreadPoolTaskScheduler outboxTaskScheduler() {
        // Kafka outbox dispatch remains serial (fixedDelay 500 ms) on this pool.
        return scheduler(2, "s3-outbox-scheduling-");
    }

    @Bean(name = "s4OutboxTaskScheduler")
    public ThreadPoolTaskScheduler s4OutboxTaskScheduler() {
        // S4 REST claim polling (fixedDelay 50 ms) must never wait behind a
        // blocked Kafka producer future on outboxTaskScheduler.
        return scheduler(2, "s3-outbox-s4-scheduling-");
    }

    @Bean(name = "s2RestRecoveryScheduler")
    public ThreadPoolTaskScheduler s2RestRecoveryScheduler() {
        // REST recovery performs sequential network calls; keep it off the
        // scheduler that drives S5 inquiry and risk-deadline enforcement.
        return scheduler(1, "s3-s2-rest-recovery-");
    }

    private static ThreadPoolTaskScheduler scheduler(int poolSize, String threadNamePrefix) {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(poolSize);
        scheduler.setThreadNamePrefix(threadNamePrefix);
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(10);
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }
}
