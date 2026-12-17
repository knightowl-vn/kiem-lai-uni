package com.universe.homepage.infrastructure.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;

import java.io.Serializable;
import java.util.Objects;

@Embeddable
public class HomepageRevisionAssetRefId implements Serializable {

    @Column(name = "revision_id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String revisionId;

    @Column(name = "scene_key", nullable = false, length = 48)
    private String sceneKey;

    @Column(name = "slot_key", nullable = false, length = 24)
    private String slotKey;

    public HomepageRevisionAssetRefId() {
    }

    public HomepageRevisionAssetRefId(String revisionId, String sceneKey, String slotKey) {
        this.revisionId = revisionId;
        this.sceneKey = sceneKey;
        this.slotKey = slotKey;
    }

    public String getRevisionId() { return revisionId; }
    public void setRevisionId(String revisionId) { this.revisionId = revisionId; }

    public String getSceneKey() { return sceneKey; }
    public void setSceneKey(String sceneKey) { this.sceneKey = sceneKey; }

    public String getSlotKey() { return slotKey; }
    public void setSlotKey(String slotKey) { this.slotKey = slotKey; }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof HomepageRevisionAssetRefId that)) return false;
        return Objects.equals(revisionId, that.revisionId)
                && Objects.equals(sceneKey, that.sceneKey)
                && Objects.equals(slotKey, that.slotKey);
    }

    @Override
    public int hashCode() {
        return Objects.hash(revisionId, sceneKey, slotKey);
    }
}
