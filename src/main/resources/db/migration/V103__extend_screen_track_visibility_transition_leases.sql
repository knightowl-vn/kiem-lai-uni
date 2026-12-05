-- ============================================================================
-- V103: Extend Screen Track Visibility Transition Journal for Staged Copy Leases,
-- Ownership, Target Destination Evidence, and Non-Destructive Recovery
-- Additive schema only; V101 and V102 remain unmodified.
-- Requires explicit owner migration execution against target MySQL 8.x instance.
-- ============================================================================

ALTER TABLE screen_track_visibility_transitions
    ADD COLUMN owner_instance_id VARCHAR(120) NULL AFTER phase,
    ADD COLUMN lease_expires_at DATETIME(6) NULL AFTER owner_instance_id,
    ADD COLUMN target_destination VARCHAR(20) NULL AFTER target_package_uuid,
    ADD COLUMN recovery_note VARCHAR(500) NULL AFTER error_code,
    ADD CONSTRAINT chk_screen_track_vis_trans_target_dest
        CHECK (target_destination IS NULL OR target_destination IN ('PUBLIC_HLS', 'PRIVATE_HLS'));

CREATE INDEX idx_screen_track_vis_trans_phase_lease
    ON screen_track_visibility_transitions (phase, lease_expires_at);
