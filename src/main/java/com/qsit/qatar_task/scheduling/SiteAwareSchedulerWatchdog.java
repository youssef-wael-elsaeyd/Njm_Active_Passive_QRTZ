package com.qsit.qatar_task.scheduling;

import com.qsit.qatar_task.site.NjmQrtzSiteRepository;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.quartz.Scheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Polls the {@code njm_qrtz_sites} control table on its own JDK thread (NOT a
 * Quartz job) and toggles this instance's scheduler: {@code start()} when this
 * site is active, {@code standby()} otherwise.
 *
 * <p><b>Why not a Quartz job?</b> {@code scheduler.standby()} halts <em>all</em>
 * triggers. A Quartz-based poller would freeze the moment this instance went to
 * standby and could never fire again to restart the scheduler — a deadlock.
 * Hence a plain {@link ScheduledExecutorService}, completely outside the Quartz
 * lifecycle.
 */
@Component
public class SiteAwareSchedulerWatchdog {

    private static final Logger log = LoggerFactory.getLogger(SiteAwareSchedulerWatchdog.class);

    private final Scheduler scheduler;
    private final NjmQrtzSiteRepository sitesRepository;
    private final String siteName;
    private final int pollIntervalSeconds;

    private ScheduledExecutorService executor;

    public SiteAwareSchedulerWatchdog(
            Scheduler scheduler,
            NjmQrtzSiteRepository sitesRepository,
            @Value("${app.site.name}") String siteName,
            @Value("${watchdog.poll-interval-seconds:5}") int pollIntervalSeconds) {
        this.scheduler = scheduler;
        this.sitesRepository = sitesRepository;
        this.siteName = siteName;
        this.pollIntervalSeconds = pollIntervalSeconds;
    }

    @PostConstruct
    public void init() {
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "site-watchdog");
            t.setDaemon(true);
            return t;
        });
        // initialDelay 0 => decide immediately at startup, then every pollIntervalSeconds.
        executor.scheduleWithFixedDelay(this::tick, 0, pollIntervalSeconds, TimeUnit.SECONDS);
        log.info("Watchdog started for site '{}', polling every {}s", siteName, pollIntervalSeconds);
    }

    void tick() {
        try {
            boolean shouldRun = sitesRepository.existsBySiteNameAndActiveTrue(siteName);
            if (shouldRun && scheduler.isInStandbyMode()) {
                scheduler.start();
                log.warn("Site '{}' ACTIVE  -> scheduler STARTED", siteName);
            } else if (!shouldRun && !scheduler.isInStandbyMode()) {
                scheduler.standby();
                log.warn("Site '{}' PASSIVE -> scheduler STOOD DOWN", siteName);
            }
            // else: already in the right state -> no-op
        } catch (Exception e) {
            // Fail-safe: never flip on a transient DB error; keep the current state.
            // (An uncaught exception would also permanently kill scheduleWithFixedDelay.)
            log.error("Watchdog tick failed for site '" + siteName + "'; state unchanged", e);
        }
    }

    @PreDestroy
    public void stop() {
        if (executor != null) {
            executor.shutdownNow();
        }
        log.info("Watchdog stopped for site '{}'", siteName);
    }
}
