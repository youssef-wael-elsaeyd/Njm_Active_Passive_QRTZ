DROP TABLE IF EXISTS njm_qrtz_sites;

CREATE TABLE njm_qrtz_sites
(
    id          BIGSERIAL PRIMARY KEY,
    site_name   VARCHAR(100) NOT NULL UNIQUE,
    is_active   BOOLEAN NOT NULL DEFAULT FALSE,

    created_at  TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at  TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- Split-brain guard: at most one active site at a time. A bad UPDATE that would
-- leave two sites active is rejected by this partial unique index.
CREATE UNIQUE INDEX ux_njm_qrtz_sites_one_active
    ON njm_qrtz_sites (is_active) WHERE is_active = TRUE;