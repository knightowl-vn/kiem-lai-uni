package com.universe.homepage.infrastructure.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;

import java.io.Serializable;
import java.util.Objects;

@Embeddable
public class HomepageMediaVersionRightsId implements Serializable {

    @Column(name = "media_asset_id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String mediaAssetId;

    @Column(name = "media_version_id", nullable = false, length = 36, columnDefinition = "CHAR(36)")
    private String mediaVersionId;

    public HomepageMediaVersionRightsId() {
    }

    public HomepageMediaVersionRightsId(String mediaAssetId, String mediaVersionId) {
        this.mediaAssetId = mediaAssetId;
        this.mediaVersionId = mediaVersionId;
    }

    public String getMediaAssetId() {
        return mediaAssetId;
    }

    public void setMediaAssetId(String mediaAssetId) {
        this.mediaAssetId = mediaAssetId;
    }

    public String getMediaVersionId() {
        return mediaVersionId;
    }

    public void setMediaVersionId(String mediaVersionId) {
        this.mediaVersionId = mediaVersionId;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof HomepageMediaVersionRightsId that)) {
            return false;
        }
        return Objects.equals(mediaAssetId, that.mediaAssetId)
                && Objects.equals(mediaVersionId, that.mediaVersionId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(mediaAssetId, mediaVersionId);
    }
}
