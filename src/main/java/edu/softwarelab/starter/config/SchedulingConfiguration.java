package edu.softwarelab.starter.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * Keep business deadline/inquiry polling isolated from outbox delivery.
 *
 * <p>The default scheduler deliberately stays single-threaded, matching the
 * service's pre-outbox-tuning scheduling behavior. The two outbox pollers get
 * a separate two-thread scheduler so a slow synchronous Kafka send cannot
 * block S4 claim polling, while increasing the global scheduler pool does not
 * cause every periodic database scan to execute concurrently on every replica.
 */
@Configuration(proxyBeanMethods = false)
public class SchedulingConfiguration {

    @Bean(name = "taskScheduler")
    public ThreadPoolTaskScheduler taskScheduler() {
        return scheduler(1, "s3-scheduling-");
    }

    @Bean(name = "outboxTaskScheduler")
    public ThreadPoolTaskScheduler outboxTaskScheduler() {
        return scheduler(2, "s3-outbox-scheduling-");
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
