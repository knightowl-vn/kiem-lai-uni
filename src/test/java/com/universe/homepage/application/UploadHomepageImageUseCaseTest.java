package com.universe.homepage.application;

import com.universe.homepage.application.dto.AdminHomepageMediaCandidateDTO;
import com.universe.homepage.application.dto.AdminHomepageMediaCandidatePageDTO;
import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.application.ports.HomepageMediaGatewayPort;
import com.universe.homepage.application.ports.HomepageMediaRightsRepositoryPort;
import com.universe.homepage.application.usecase.ListHomepageMediaCandidatesUseCase;
import com.universe.homepage.application.usecase.UploadHomepageImageUseCase;
import com.universe.homepage.domain.HomepageRightsStatus;
import com.universe.homepage.infrastructure.media.HomepageMediaGatewayAdapter;
import com.universe.media.contracts.dto.FindActiveMediaAssetsKeysetQuery;
import com.universe.media.contracts.dto.GenerateImageVariantRequestDTO;
import com.universe.media.contracts.dto.MediaAssetCandidateDTO;
import com.universe.media.contracts.dto.MediaAssetDetailDTO;
import com.universe.media.contracts.dto.MediaAssetStatusDTO;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.dto.MediaVersionDTO;
import com.universe.media.contracts.dto.MediaVisibilityDTO;
import com.universe.media.contracts.dto.UploadMediaAssetRequestDTO;
import com.universe.media.contracts.dto.UploadMediaAssetResponseDTO;
import com.universe.media.contracts.interfaces.MediaContract;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * UIUX-HOME06C.1 regression suite verifying direct Homepage image upload validation, server-controlled
 * {@code homepage} client-tag assignment, fail-closed {@code PENDING_RIGHTS} separation, and bounded
 * keyset pagination beyond the first 30 candidates.
 */
class UploadHomepageImageUseCaseTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-16T10:00:00Z");
    private static final byte[] VALID_PNG = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4};
    private static final byte[] VALID_JPEG = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 16};
    private static final byte[] VALID_WEBP = new byte[]{'R', 'I', 'F', 'F', 12, 0, 0, 0, 'W', 'E', 'B', 'P', 0, 0};

    @Test
    @DisplayName("HOME06C1-1 / CLOSE01: Valid image upload normalizes filename, preserves asset/version ID, never fabricates approval rows, and is immediately publishEligible")
    void validImageUploadDelegatesCleanlyAndIsEligibleWithoutManualApproval() {
        HomepageMediaGatewayPort gateway = mock(HomepageMediaGatewayPort.class);
        HomepageMediaRightsRepositoryPort rightsRepo = mock(HomepageMediaRightsRepositoryPort.class);

        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        String url = "https://res.cloudinary.com/demo/image/upload/v1/hero.webp";
        String thumb = "https://res.cloudinary.com/demo/image/upload/w_600/v1/hero.webp";

        when(gateway.uploadHomepageImage(any(), eq((long) VALID_WEBP.length), eq("image/webp"), eq("hero-scene.webp")))
                .thenReturn(new HomepageMediaAssetInfo(
                        assetId, versionId, 1, true, "IMAGE", "PUBLIC", "ACTIVE",
                        "hero-scene.webp", "image/webp", VALID_WEBP.length, url, thumb, false
                ));
        when(rightsRepo.findRightsByAssetVersion(assetId, versionId)).thenReturn(HomepageRightsStatus.PENDING_RIGHTS);

        UploadHomepageImageUseCase useCase = new UploadHomepageImageUseCase(gateway, rightsRepo);
        AdminHomepageMediaCandidateDTO dto = useCase.execute(
                new ByteArrayInputStream(VALID_WEBP),
                VALID_WEBP.length,
                "image/webp; charset=binary",
                "C:\\fakepath\\hero-scene.webp"
        );

        assertThat(dto.assetId()).isEqualTo(assetId);
        assertThat(dto.currentVersionId()).isEqualTo(versionId);
        assertThat(dto.currentVersionNumber()).isEqualTo(1);
        assertThat(dto.originalFilename()).isEqualTo("hero-scene.webp");
        assertThat(dto.publicDeliveryUrl()).isEqualTo(url);
        assertThat(dto.thumbnailUrl()).isEqualTo(thumb);
        assertThat(dto.rightsStatus()).isEqualTo("PENDING_RIGHTS");
        assertThat(dto.publishEligible()).isTrue();

        // Must NEVER fabricate approval rows or verification notes on upload
        verify(rightsRepo, never()).upsertRights(any(), any(), any(), any(), any());
        verify(rightsRepo, never()).upsertVersionRights(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("HOME06C1-2: Rejects invalid MIME, invalid extension, spoofed magic bytes, empty and >10MB files before storage")
    void rejectsInvalidMimeExtensionSpoofedMagicBytesEmptyAndOversizedFiles() {
        HomepageMediaGatewayPort gateway = mock(HomepageMediaGatewayPort.class);
        HomepageMediaRightsRepositoryPort rightsRepo = mock(HomepageMediaRightsRepositoryPort.class);
        UploadHomepageImageUseCase useCase = new UploadHomepageImageUseCase(gateway, rightsRepo);

        // Unsupported MIME (SVG)
        assertThatThrownBy(() -> useCase.execute(
                new ByteArrayInputStream("<svg/>".getBytes()), 6, "image/svg+xml", "hero.svg"
        )).isInstanceOf(IllegalArgumentException.class);

        // Unsupported extension
        assertThatThrownBy(() -> useCase.execute(
                new ByteArrayInputStream(VALID_PNG), VALID_PNG.length, "image/png", "hero.exe"
        )).isInstanceOf(IllegalArgumentException.class);

        // Spoofed magic bytes (plain text claiming to be PNG)
        assertThatThrownBy(() -> useCase.execute(
                new ByteArrayInputStream("not-really-a-png-file".getBytes()), 21, "image/png", "fake.png"
        )).isInstanceOf(IllegalArgumentException.class);

        // Empty stream
        assertThatThrownBy(() -> useCase.execute(
                new ByteArrayInputStream(new byte[0]), 0, "image/png", "empty.png"
        )).isInstanceOf(IllegalArgumentException.class);

        // Declared size > 10 MB
        assertThatThrownBy(() -> useCase.execute(
                new ByteArrayInputStream(VALID_JPEG), UploadHomepageImageUseCase.MAX_IMAGE_SIZE_BYTES + 1, "image/jpeg", "huge.jpg"
        )).isInstanceOf(IllegalArgumentException.class);

        verify(gateway, never()).uploadHomepageImage(any(), anyLong(), anyString(), anyString());
    }

    @Test
    @DisplayName("HOME06C1-3: Gateway assigns server-controlled homepage tag, requests w600 variant best-effort, and trusts authoritative resolver")
    void gatewayUploadsWithHomepageTagGeneratesBestEffortVariantAndInspectsAuthoritatively() {
        MediaContract mediaContract = mock(MediaContract.class);
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        String url = "https://res.cloudinary.com/demo/image/upload/v1/uploaded.png";

        when(mediaContract.uploadAsset(any())).thenReturn(UploadMediaAssetResponseDTO.newlyAllocated(assetId));
        // Even if variant generation throws, upload succeeds cleanly
        doThrow(new RuntimeException("transient variant error"))
                .when(mediaContract).generateImageVariant(any(GenerateImageVariantRequestDTO.class));
        when(mediaContract.getAssetDetail(assetId)).thenReturn(Optional.of(
                new MediaAssetDetailDTO(assetId, MediaTypeDTO.IMAGE, MediaVisibilityDTO.PUBLIC, MediaAssetStatusDTO.ACTIVE, 1, FIXED_NOW, FIXED_NOW,
                        new MediaVersionDTO(versionId, assetId, 1, url, "image/png", VALID_PNG.length, "uploaded.png", FIXED_NOW))
        ));
        when(mediaContract.resolvePublicImageDeliveryUrls(anyCollection(), isNull(String.class), eq(true)))
                .thenReturn(Map.of(assetId, url));
        when(mediaContract.resolvePublicImageDeliveryUrls(anyCollection(), eq("w600"), eq(true)))
                .thenReturn(Map.of(assetId, url));

        HomepageMediaGatewayAdapter adapter = new HomepageMediaGatewayAdapter(mediaContract, () -> FIXED_NOW);
        HomepageMediaAssetInfo info = adapter.uploadHomepageImage(
                new ByteArrayInputStream(VALID_PNG), VALID_PNG.length, "image/png", "uploaded.png"
        );

        ArgumentCaptor<UploadMediaAssetRequestDTO> reqCap = ArgumentCaptor.forClass(UploadMediaAssetRequestDTO.class);
        verify(mediaContract).uploadAsset(reqCap.capture());
        assertThat(reqCap.getValue().clientTag()).isEqualTo("homepage");
        assertThat(reqCap.getValue().mediaType()).isEqualTo(MediaTypeDTO.IMAGE);
        assertThat(reqCap.getValue().visibility()).isEqualTo(MediaVisibilityDTO.PUBLIC);
        assertThat(reqCap.getValue().originalFilename()).isEqualTo("uploaded.png");

        verify(mediaContract).generateImageVariant(new GenerateImageVariantRequestDTO(assetId, 600));
        assertThat(info.assetId()).isEqualTo(assetId);
        assertThat(info.currentVersionId()).isEqualTo(versionId);
        assertThat(info.publicDeliveryUrl()).isEqualTo(url);
    }

    @Test
    @DisplayName("HOME06C1-4: Keyset pagination returns bounded page + next cursor so uploads beyond page 1 remain discoverable")
    void keysetPaginationDiscoversAssetsBeyondFirstPageAndRejectsPartialCursor() {
        MediaContract mediaContract = mock(MediaContract.class);
        HomepageMediaRightsRepositoryPort rightsRepo = mock(HomepageMediaRightsRepositoryPort.class);

        UUID id1 = UUID.randomUUID();
        UUID ver1 = UUID.randomUUID();
        UUID id2 = UUID.randomUUID();
        UUID ver2 = UUID.randomUUID();
        UUID id3 = UUID.randomUUID();
        Instant t1 = FIXED_NOW.minusSeconds(300);
        Instant t2 = FIXED_NOW.minusSeconds(200);
        Instant t3 = FIXED_NOW.minusSeconds(100);

        // Requesting limit=2 fetches 3 rows -> hasMore=true, nextCursor=(t2, id2)
        when(mediaContract.findActiveAssetsByClientTagKeyset(any())).thenReturn(List.of(
                new MediaAssetCandidateDTO(id1, t1),
                new MediaAssetCandidateDTO(id2, t2),
                new MediaAssetCandidateDTO(id3, t3)
        ));
        when(mediaContract.getAssetDetail(id1)).thenReturn(Optional.of(
                new MediaAssetDetailDTO(id1, MediaTypeDTO.IMAGE, MediaVisibilityDTO.PUBLIC, MediaAssetStatusDTO.ACTIVE, 1, t1, t1,
                        new MediaVersionDTO(ver1, id1, 1, "https://res.cloudinary.com/demo/image/upload/v1/1.png", "image/png", 100L, "1.png", t1))
        ));
        when(mediaContract.getAssetDetail(id2)).thenReturn(Optional.of(
                new MediaAssetDetailDTO(id2, MediaTypeDTO.IMAGE, MediaVisibilityDTO.PUBLIC, MediaAssetStatusDTO.ACTIVE, 1, t2, t2,
                        new MediaVersionDTO(ver2, id2, 1, "https://res.cloudinary.com/demo/image/upload/v1/2.png", "image/png", 100L, "2.png", t2))
        ));
        when(mediaContract.resolvePublicImageDeliveryUrls(anyCollection(), isNull(String.class), eq(true))).thenReturn(Map.of(
                id1, "https://res.cloudinary.com/demo/image/upload/v1/1.png",
                id2, "https://res.cloudinary.com/demo/image/upload/v1/2.png"
        ));
        when(mediaContract.resolvePublicImageDeliveryUrls(anyCollection(), eq("w600"), eq(true))).thenReturn(Map.of());
        when(rightsRepo.findRightsByAssetVersionKeys(anyCollection())).thenReturn(Map.of());

        HomepageMediaGatewayAdapter adapter = new HomepageMediaGatewayAdapter(mediaContract, () -> FIXED_NOW);
        ListHomepageMediaCandidatesUseCase useCase = new ListHomepageMediaCandidatesUseCase(adapter, rightsRepo);

        AdminHomepageMediaCandidatePageDTO page1 = useCase.executePage("homepage", null, null, null, 2);
        assertThat(page1.items()).hasSize(2);
        assertThat(page1.hasMore()).isTrue();
        assertThat(page1.upperBound()).isEqualTo(FIXED_NOW);
        assertThat(page1.nextAfterCreatedAt()).isEqualTo(t2);
        assertThat(page1.nextAfterAssetId()).isEqualTo(id2);

        ArgumentCaptor<FindActiveMediaAssetsKeysetQuery> cap = ArgumentCaptor.forClass(FindActiveMediaAssetsKeysetQuery.class);
        verify(mediaContract).findActiveAssetsByClientTagKeyset(cap.capture());
        assertThat(cap.getValue().pageSize()).isEqualTo(3); // limit + 1 lookahead
        assertThat(cap.getValue().lastCreatedAt()).isNull();

        // Partial cursor must be rejected
        assertThatThrownBy(() -> useCase.executePage("homepage", FIXED_NOW, t2, null, 2))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
