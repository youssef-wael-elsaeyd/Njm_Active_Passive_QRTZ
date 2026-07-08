package com.qsit.qatar_task.site;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDateTime;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Control-table row that says which site currently "owns" the Quartz scheduler.
 * Maps the existing {@code njm_qrtz_sites} table (see db/02-njm-qrtz-sites.sql).
 *
 * <p>The watchdog reads this table on its own thread and starts/stands-down the
 * scheduler based on {@link #active}.
 */
@Entity
@Table(name = "njm_qrtz_sites")
@Getter
@Setter
@NoArgsConstructor
public class NjmQrtzSite {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private Long id;

    @Column(name = "site_name", nullable = false, unique = true)
    private String siteName;

    @Column(name = "is_active", nullable = false)
    private boolean active;

    @Column(name = "created_at", insertable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", insertable = false, updatable = false)
    private LocalDateTime updatedAt;
}
