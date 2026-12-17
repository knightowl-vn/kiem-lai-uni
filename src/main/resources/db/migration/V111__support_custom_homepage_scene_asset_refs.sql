-- ============================================================================
-- V111: Support Administrator-Created Custom Cinematic Homepage Scenes (v1.3)
-- ============================================================================
-- Additive migration only. Preserves V109 and V110 untouched.
-- Widens homepage_revision_asset_refs.scene_key from VARCHAR(24) to VARCHAR(48)
-- and updates chk_homepage_rev_asset_refs_scene so version-pinned Media
-- references for controlled custom scenes (CUSTOM_<8-32 uppercase alphanumeric>)
-- participate in the exact same reference-protection and lock guarantees as
-- the 6 canonical core scenes.
-- ============================================================================

ALTER TABLE homepage_revision_asset_refs
    DROP CHECK chk_homepage_rev_asset_refs_scene;

ALTER TABLE homepage_revision_asset_refs
    MODIFY COLUMN scene_key VARCHAR(48) NOT NULL;

ALTER TABLE homepage_revision_asset_refs
    ADD CONSTRAINT chk_homepage_rev_asset_refs_scene CHECK (
        scene_key IN ('HERO', 'NOVEL', 'SCREEN', 'WIKI', 'COMMUNITY', 'FOOTER')
        OR scene_key REGEXP '^CUSTOM_[A-Z0-9]{8,32}$'
    );
