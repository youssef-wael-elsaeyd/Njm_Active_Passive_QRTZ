package com.qsit.qatar_task.scheduling;

import org.quartz.Job;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;

/**
 * The one test job. It just logs which site and which Quartz instance fired it,
 * so you can watch the job fail over between two running instances.
 *
 * <p>Spring Boot autowires Quartz job instances, so {@code app.site.name} is
 * injected from <em>this JVM's</em> config — reflecting the node that actually
 * ran the job (not a value persisted in the shared, clustered job store).
 */
public class HelloJob implements Job {

    private static final Logger log = LoggerFactory.getLogger(HelloJob.class);

    @Value("${app.site.name:UNKNOWN}")
    private String site;

    @Override
    public void execute(JobExecutionContext context) throws JobExecutionException {
        String instanceId;
        try {
            instanceId = context.getScheduler().getSchedulerInstanceId();
        } catch (Exception e) {
            instanceId = "?";
        }
        log.info(">>> HelloJob FIRED  |  site={}  |  quartzInstanceId={}", site, instanceId);
    }
}
