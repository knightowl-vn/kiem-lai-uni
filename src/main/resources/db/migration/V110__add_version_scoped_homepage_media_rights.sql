-- ============================================================================
-- V110: Version-Scoped Homepage Public Usage-Rights Clearance (INT-F02)
-- Forward-only, additive migration. V1-V109 remain unmodified.
-- Conservative fail-closed policy:
--   - PUBLIC_RIGHTS_APPROVED must be explicitly granted per (media_asset_id, media_version_id).
--   - Uploading a new Media version never auto-inherits rights from an older version.
--   - Historical pinned versions retain their own explicit version-scoped approval.
--   - Asset-level REVOKED in homepage_media_rights continues to fail closed across all versions.
-- ============================================================================

CREATE TABLE homepage_media_version_rights (
    media_asset_id CHAR(36) NOT NULL,
    media_version_id CHAR(36) NOT NULL,
    rights_status VARCHAR(32) NOT NULL DEFAULT 'PENDING_RIGHTS',
    rights_note VARCHAR(255) NULL,
    updated_at DATETIME(6) NOT NULL,
    updated_by_user_id CHAR(36) NULL,

    CONSTRAINT pk_homepage_media_version_rights
        PRIMARY KEY (media_asset_id, media_version_id),

    CONSTRAINT chk_homepage_media_ver_rights_status
        CHECK (rights_status IN ('PENDING_RIGHTS', 'PUBLIC_RIGHTS_APPROVED', 'REVOKED'))
)
ENGINE = InnoDB
DEFAULT CHARACTER SET = utf8mb4
COLLATE = utf8mb4_unicode_ci;

CREATE INDEX idx_homepage_media_ver_rights_status
    ON homepage_media_version_rights (rights_status, media_asset_id, media_version_id);
