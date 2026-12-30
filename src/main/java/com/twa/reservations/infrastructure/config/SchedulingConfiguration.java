package com.twa.reservations.infrastructure.config;

import com.twa.reservations.infrastructure.logging.MdcTaskDecorator;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * Enables the scheduled tasks and gives them their own pool.
 *
 * <p>The pool is separate from the one that serves the requests: dispatching
 * notifications is I/O against an external service that can be slow, and it
 * must not compete for the threads that answer the users.
 *
 * <h2>No task can be born without a correlation id</h2>
 * The {@link MdcTaskDecorator} goes on the scheduler and not inside each
 * {@code @Scheduled}. The difference is not one of style: placed here, a new
 * scheduled task inherits the id without its author having to remember
 * anything, and the rule "every log record carries a correlationId" stops
 * depending on a code review. Each task then refines it with
 * {@code MdcTaskDecorator.adopt(name)} so that the id names it.
 */
@Configuration
@EnableScheduling
@EnableConfigurationProperties({OutboxProperties.class, AirportCatalogProperties.class})
public class SchedulingConfiguration {

    @Bean
    public TaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        // Three tasks: the outbox relay, the purge and headroom so that a slow
        // relay run does not delay the next one.
        scheduler.setPoolSize(3);
        scheduler.setThreadNamePrefix("reservations-sched-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(20);
        scheduler.setTaskDecorator(new MdcTaskDecorator());
        return scheduler;
    }
}
