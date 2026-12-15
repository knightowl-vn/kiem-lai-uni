-- ============================================================================
-- V109: Homepage Configuration, Durable Revisions, Version-Pinned Asset Refs,
--       and Public Usage-Rights Clearance Registry (UIUX-HOME06B.3 / Contract v1.1)
-- Forward-only, additive migration. V1-V108 applied migrations remain unmodified.
-- ============================================================================

-- 1. Durable Homepage revision snapshots (DRAFT / PUBLISHED / SUPERSEDED).
--    payload_json stores schemaVersion=2 (6 fixed scenes, focal*, content*, typography*, version-pinned media IDs).
CREATE TABLE homepage_revisions (
    id CHAR(36) NOT NULL,
    revision_number INT NOT NULL,
    status VARCHAR(24) NOT NULL,
    schema_version INT NOT NULL DEFAULT 2,
    payload_json LONGTEXT NOT NULL,
    change_note VARCHAR(140) NULL,
    source_revision_id CHAR(36) NULL,
    created_at DATETIME(6) NOT NULL,
    created_by_user_id CHAR(36) NULL,
    published_at DATETIME(6) NULL,
    published_by_user_id CHAR(36) NULL,
    version BIGINT NOT NULL DEFAULT 0,

    CONSTRAINT pk_homepage_revisions
        PRIMARY KEY (id),

    CONSTRAINT fk_homepage_revisions_source
        FOREIGN KEY (source_revision_id)
        REFERENCES homepage_revisions (id)
        ON UPDATE RESTRICT
        ON DELETE SET NULL,

    CONSTRAINT chk_homepage_revisions_number
        CHECK (revision_number >= 0),

    CONSTRAINT chk_homepage_revisions_status
        CHECK (status IN ('DRAFT', 'PUBLISHED', 'SUPERSEDED')),

    CONSTRAINT chk_homepage_revisions_schema_version
        CHECK (schema_version >= 1),

    CONSTRAINT chk_homepage_revisions_version
        CHECK (version >= 0)
)
ENGINE = InnoDB
DEFAULT CHARACTER SET = utf8mb4
COLLATE = utf8mb4_unicode_ci;

CREATE INDEX idx_homepage_revisions_status_num
    ON homepage_revisions (status, revision_number DESC, id);

CREATE INDEX idx_homepage_revisions_num
    ON homepage_revisions (revision_number DESC, id);

-- 2. Singleton Homepage configuration pointer with optimistic locking.
CREATE TABLE homepage_config_state (
    config_key VARCHAR(32) NOT NULL,
    published_revision_id CHAR(36) NULL,
    draft_revision_id CHAR(36) NULL,
    version BIGINT NOT NULL DEFAULT 0,
    updated_at DATETIME(6) NOT NULL,
    updated_by_user_id CHAR(36) NULL,

    CONSTRAINT pk_homepage_config_state
        PRIMARY KEY (config_key),

    CONSTRAINT fk_homepage_config_state_published
        FOREIGN KEY (published_revision_id)
        REFERENCES homepage_revisions (id)
        ON UPDATE RESTRICT
        ON DELETE RESTRICT,

    CONSTRAINT fk_homepage_config_state_draft
        FOREIGN KEY (draft_revision_id)
        REFERENCES homepage_revisions (id)
        ON UPDATE RESTRICT
        ON DELETE RESTRICT,

    CONSTRAINT chk_homepage_config_state_key
        CHECK (config_key = 'DEFAULT'),

    CONSTRAINT chk_homepage_config_state_version
        CHECK (version >= 0)
)
ENGINE = InnoDB
DEFAULT CHARACTER SET = utf8mb4
COLLATE = utf8mb4_unicode_ci;

-- 3. Version-pinned media references owned by Homepage revisions.
--    Scalar media_asset_id / media_version_id (no cross-context FK to media_assets).
--    Indexed on media_asset_id for transactional FOR UPDATE protection against delete/archive/visibility downgrade.
CREATE TABLE homepage_revision_asset_refs (
    revision_id CHAR(36) NOT NULL,
    scene_key VARCHAR(24) NOT NULL,
    slot_key VARCHAR(24) NOT NULL,
    media_asset_id CHAR(36) NOT NULL,
    media_version_id CHAR(36) NULL,
    created_at DATETIME(6) NOT NULL,

    CONSTRAINT pk_homepage_revision_asset_refs
        PRIMARY KEY (revision_id, scene_key, slot_key),

    CONSTRAINT fk_homepage_rev_asset_refs_revision
        FOREIGN KEY (revision_id)
        REFERENCES homepage_revisions (id)
        ON UPDATE RESTRICT
        ON DELETE CASCADE,

    CONSTRAINT chk_homepage_rev_asset_refs_scene
        CHECK (scene_key IN ('HERO', 'NOVEL', 'SCREEN', 'WIKI', 'COMMUNITY', 'FOOTER')),

    CONSTRAINT chk_homepage_rev_asset_refs_slot
        CHECK (slot_key IN ('DESKTOP_IMAGE', 'MOBILE_IMAGE', 'DESKTOP_VIDEO', 'MOBILE_VIDEO'))
)
ENGINE = InnoDB
DEFAULT CHARACTER SET = utf8mb4
COLLATE = utf8mb4_unicode_ci;

CREATE INDEX idx_homepage_rev_asset_refs_asset
    ON homepage_revision_asset_refs (media_asset_id, revision_id);

CREATE INDEX idx_homepage_rev_asset_refs_asset_version
    ON homepage_revision_asset_refs (media_asset_id, media_version_id);

-- 4. Homepage public usage-rights clearance registry (distinct from MediaVisibility.PUBLIC).
--    Absence of a row defaults fail-closed to PENDING_RIGHTS.
CREATE TABLE homepage_media_rights (
    media_asset_id CHAR(36) NOT NULL,
    rights_status VARCHAR(32) NOT NULL DEFAULT 'PENDING_RIGHTS',
    rights_note VARCHAR(255) NULL,
    updated_at DATETIME(6) NOT NULL,
    updated_by_user_id CHAR(36) NULL,

    CONSTRAINT pk_homepage_media_rights
        PRIMARY KEY (media_asset_id),

    CONSTRAINT chk_homepage_media_rights_status
        CHECK (rights_status IN ('PENDING_RIGHTS', 'PUBLIC_RIGHTS_APPROVED', 'REVOKED'))
)
ENGINE = InnoDB
DEFAULT CHARACTER SET = utf8mb4
COLLATE = utf8mb4_unicode_ci;

CREATE INDEX idx_homepage_media_rights_status
    ON homepage_media_rights (rights_status, media_asset_id);
