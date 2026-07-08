package com.qsit.qatar_task.scheduling;

import org.quartz.JobBuilder;
import org.quartz.JobDetail;
import org.quartz.SimpleScheduleBuilder;
import org.quartz.Trigger;
import org.quartz.TriggerBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Registers the demo job and its trigger. Spring Boot picks up the {@link JobDetail}
 * and {@link Trigger} beans and stores them in the clustered JDBC job store shared
 * by every instance.
 *
 * <p>Note: the scheduler itself is configured with {@code spring.quartz.auto-startup=false},
 * so booting an instance only <em>registers</em> the job — nothing fires until the
 * {@link SiteAwareSchedulerWatchdog} calls {@code scheduler.start()} for the active site.
 */
@Configuration
public class QuartzConfig {

    @Bean
    public JobDetail helloJobDetail() {
        return JobBuilder.newJob(HelloJob.class)
                .withIdentity("helloJob", "demo")
                .storeDurably()
                .build();
    }

    @Bean
    public Trigger helloTrigger(JobDetail helloJobDetail) {
        return TriggerBuilder.newTrigger()
                .forJob(helloJobDetail)
                .withIdentity("helloTrigger", "demo")
                .withSchedule(SimpleScheduleBuilder.simpleSchedule()
                        .withIntervalInSeconds(10)
                        .repeatForever()
                        // On resume after standby, keep the cadence instead of
                        // storm-firing everything missed while passive.
                        .withMisfireHandlingInstructionNextWithRemainingCount())
                .build();
    }
}
