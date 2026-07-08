package com.qsit.qatar_task.site;

import org.springframework.data.jpa.repository.JpaRepository;

/**
 * Reads the {@code njm_qrtz_sites} control table. No caching — the watchdog
 * polls frequently and always wants a fresh read so a flag flip on the shared
 * DB is seen within one poll interval.
 */
public interface NjmQrtzSiteRepository extends JpaRepository<NjmQrtzSite, Long> {

    /** @return true if a row with the given name currently has is_active = true. */
    boolean existsBySiteNameAndActiveTrue(String siteName);
}
