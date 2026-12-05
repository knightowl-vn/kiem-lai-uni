-- ============================================================================
-- V104: Monotonic Claim Generation Fencing for Transition Journal Leases
-- Additive schema only; V101, V102, and V103 remain unmodified.
-- Requires explicit owner migration execution against target MySQL 8.x instance.
-- ============================================================================

ALTER TABLE screen_track_visibility_transitions
    ADD COLUMN claim_generation BIGINT NOT NULL DEFAULT 1 AFTER lease_expires_at,
    ADD CONSTRAINT chk_screen_track_vis_trans_claim_gen CHECK (claim_generation >= 1);
