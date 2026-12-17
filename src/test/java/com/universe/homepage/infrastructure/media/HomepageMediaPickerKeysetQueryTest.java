package com.universe.homepage.infrastructure.media;

import com.universe.homepage.application.dto.AdminHomepageMediaCandidateDTO;
import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.application.ports.HomepageMediaRightsRepositoryPort;
import com.universe.homepage.application.usecase.ListHomepageMediaCandidatesUseCase;
import com.universe.homepage.domain.HomepageAssetVersionKey;
import com.universe.homepage.domain.HomepageRightsStatus;
import com.universe.media.contracts.dto.FindActiveMediaAssetsKeysetQuery;
import com.universe.media.contracts.dto.MediaAssetCandidateDTO;
import com.universe.media.contracts.dto.MediaAssetDetailDTO;
import com.universe.media.contracts.dto.MediaAssetStatusDTO;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.dto.MediaVersionDTO;
import com.universe.media.contracts.dto.MediaVisibilityDTO;
import com.universe.media.contracts.interfaces.MediaContract;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SMOKE-F01 permanent regression suite exercising the real
 * {@link HomepageMediaGatewayAdapter#listPickerCandidates(String, int)} keyset query construction
 * and {@link ListHomepageMediaCandidatesUseCase} end-to-end (DB-free).
 */
class HomepageMediaPickerKeysetQueryTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-16T09:30:00Z");
    private static final ClockPort FIXED_CLOCK = () -> FIXED_NOW;

    @Test
    @DisplayName("SMOKE-F01-1/2/3/6: listPickerCandidates uses ClockPort upper bound, valid first-page cursor, and handles empty list")
    void listPickerCandidatesConstructsValidInitialKeysetQueryUsingClockAndHandlesEmptyResult() {
        MediaContract mediaContract = mock(MediaContract.class);
        when(mediaContract.findActiveAssetsByClientTagKeyset(any())).thenReturn(List.of());

        HomepageMediaGatewayAdapter adapter = new HomepageMediaGatewayAdapter(mediaContract, FIXED_CLOCK);
        List<HomepageMediaAssetInfo> result = adapter.listPickerCandidates("homepage", 24);

        assertThat(result).isEmpty();

        ArgumentCaptor<FindActiveMediaAssetsKeysetQuery> captor =
                ArgumentCaptor.forClass(FindActiveMediaAssetsKeysetQuery.class);
        verify(mediaContract).findActiveAssetsByClientTagKeyset(captor.capture());

        FindActiveMediaAssetsKeysetQuery query = captor.getValue();
        assertThat(query.clientTag()).isEqualTo("homepage");
        assertThat(query.createdBeforeUpperBound()).isEqualTo(FIXED_NOW);
        assertThat(query.lastCreatedAt()).isNull();
        assertThat(query.lastAssetId()).isNull();
        assertThat(query.pageSize()).isEqualTo(24);
    }

    @Test
    @DisplayName("SMOKE-F01-4/5: Handles default/explicit trimmed client tags, rejects >64-char tags, and clamps limits to [1, 30]")
    void handlesDefaultAndExplicitTagsRejectsOverlongTagAndBoundsLimit() {
        MediaContract mediaContract = mock(MediaContract.class);
        when(mediaContract.findActiveAssetsByClientTagKeyset(any())).thenReturn(List.of());

        HomepageMediaGatewayAdapter adapter = new HomepageMediaGatewayAdapter(mediaContract, FIXED_CLOCK);

        // Blank/null tag defaults to "homepage"; non-positive limit clamps to 1
        adapter.listPickerCandidates(null, 0);
        adapter.listPickerCandidates("   ", -10);
        // Explicit trimmed tag preserved; >30 limit clamps to 30
        adapter.listPickerCandidates("  homepage.hero  ", 999);

        ArgumentCaptor<FindActiveMediaAssetsKeysetQuery> captor =
                ArgumentCaptor.forClass(FindActiveMediaAssetsKeysetQuery.class);
        verify(mediaContract, org.mockito.Mockito.times(3)).findActiveAssetsByClientTagKeyset(captor.capture());

        List<FindActiveMediaAssetsKeysetQuery> queries = captor.getAllValues();
        assertThat(queries.get(0).clientTag()).isEqualTo("homepage");
        assertThat(queries.get(0).pageSize()).isEqualTo(1);
        assertThat(queries.get(0).createdBeforeUpperBound()).isEqualTo(FIXED_NOW);

        assertThat(queries.get(1).clientTag()).isEqualTo("homepage");
        assertThat(queries.get(1).pageSize()).isEqualTo(1);

        assertThat(queries.get(2).clientTag()).isEqualTo("homepage.hero");
        assertThat(queries.get(2).pageSize()).isEqualTo(30);
        assertThat(queries.get(2).lastCreatedAt()).isNull();
        assertThat(queries.get(2).lastAssetId()).isNull();

        // >64-char client tag fails fast before calling MediaContract
        String tooLongTag = "a".repeat(65);
        assertThatThrownBy(() -> adapter.listPickerCandidates(tooLongTag, 24))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("SMOKE-F01-7/8: Eligible image preserves asset/version/delivery URL while ineligible/raw/private/video assets stay blocked")
    void pickerPreservesEligibleDeliveryAndEnforcesAllIneligibleMediaSafeguards() {
        MediaContract mediaContract = mock(MediaContract.class);
        HomepageMediaRightsRepositoryPort rightsRepo = mock(HomepageMediaRightsRepositoryPort.class);

        UUID eligibleId = UUID.randomUUID();
        UUID eligibleVerId = UUID.randomUUID();
        UUID rawBypassId = UUID.randomUUID();
        UUID rawBypassVerId = UUID.randomUUID();
        UUID privateId = UUID.randomUUID();
        UUID privateVerId = UUID.randomUUID();
        UUID pendingRightsId = UUID.randomUUID();
        UUID pendingRightsVerId = UUID.randomUUID();
        UUID videoId = UUID.randomUUID();
        UUID videoVerId = UUID.randomUUID();

        String approvedUrl = "https://res.cloudinary.com/demo/image/upload/v1/hero.webp";
        String approvedThumb = "https://res.cloudinary.com/demo/image/upload/w_600/v1/hero.webp";
        String pendingUrl = "https://res.cloudinary.com/demo/image/upload/v1/pending.webp";

        when(mediaContract.findActiveAssetsByClientTagKeyset(any())).thenReturn(List.of(
                new MediaAssetCandidateDTO(eligibleId, FIXED_NOW.minusSeconds(120)),
                new MediaAssetCandidateDTO(rawBypassId, FIXED_NOW.minusSeconds(90)),
                new MediaAssetCandidateDTO(privateId, FIXED_NOW.minusSeconds(60)),
                new MediaAssetCandidateDTO(pendingRightsId, FIXED_NOW.minusSeconds(30)),
                new MediaAssetCandidateDTO(videoId, FIXED_NOW.minusSeconds(10))
        ));

        when(mediaContract.getAssetDetail(eligibleId)).thenReturn(Optional.of(
                new MediaAssetDetailDTO(eligibleId, MediaTypeDTO.IMAGE, MediaVisibilityDTO.PUBLIC, MediaAssetStatusDTO.ACTIVE, 1, FIXED_NOW, FIXED_NOW,
                        new MediaVersionDTO(eligibleVerId, eligibleId, 1, approvedUrl, "image/webp", 80_000L, "hero.webp", FIXED_NOW))
        ));
        when(mediaContract.getAssetDetail(rawBypassId)).thenReturn(Optional.of(
                new MediaAssetDetailDTO(rawBypassId, MediaTypeDTO.IMAGE, MediaVisibilityDTO.PUBLIC, MediaAssetStatusDTO.ACTIVE, 1, FIXED_NOW, FIXED_NOW,
                        new MediaVersionDTO(rawBypassVerId, rawBypassId, 1, "https://unapproved.example.com/raw.webp", "image/webp", 40_000L, "raw.webp", FIXED_NOW))
        ));
        when(mediaContract.getAssetDetail(privateId)).thenReturn(Optional.of(
                new MediaAssetDetailDTO(privateId, MediaTypeDTO.IMAGE, MediaVisibilityDTO.PRIVATE, MediaAssetStatusDTO.ACTIVE, 1, FIXED_NOW, FIXED_NOW,
                        new MediaVersionDTO(privateVerId, privateId, 1, "https://res.cloudinary.com/demo/image/upload/v1/priv.webp", "image/webp", 40_000L, "priv.webp", FIXED_NOW))
        ));
        when(mediaContract.getAssetDetail(pendingRightsId)).thenReturn(Optional.of(
                new MediaAssetDetailDTO(pendingRightsId, MediaTypeDTO.IMAGE, MediaVisibilityDTO.PUBLIC, MediaAssetStatusDTO.ACTIVE, 1, FIXED_NOW, FIXED_NOW,
                        new MediaVersionDTO(pendingRightsVerId, pendingRightsId, 1, pendingUrl, "image/webp", 50_000L, "pending.webp", FIXED_NOW))
        ));
        when(mediaContract.getAssetDetail(videoId)).thenReturn(Optional.of(
                new MediaAssetDetailDTO(videoId, MediaTypeDTO.VIDEO, MediaVisibilityDTO.PUBLIC, MediaAssetStatusDTO.ACTIVE, 1, FIXED_NOW, FIXED_NOW,
                        new MediaVersionDTO(videoVerId, videoId, 1, "https://r2-hls-private.example.com/ep1/master.m3u8", "application/vnd.apple.mpegurl", 1024L, "master.m3u8", FIXED_NOW))
        ));

        // Authoritative resolver approves ONLY eligibleId and pendingRightsId (rejects rawBypassId, privateId, videoId)
        when(mediaContract.resolvePublicImageDeliveryUrls(anyCollection(), isNull(String.class), eq(true)))
                .thenReturn(Map.of(eligibleId, approvedUrl, pendingRightsId, pendingUrl));
        when(mediaContract.resolvePublicImageDeliveryUrls(anyCollection(), eq("w600"), eq(true)))
                .thenReturn(Map.of(eligibleId, approvedThumb, pendingRightsId, pendingUrl));

        when(rightsRepo.findRightsByAssetVersionKeys(anyCollection())).thenReturn(Map.of(
                HomepageAssetVersionKey.of(eligibleId, eligibleVerId), HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED,
                HomepageAssetVersionKey.of(rawBypassId, rawBypassVerId), HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED,
                HomepageAssetVersionKey.of(privateId, privateVerId), HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED,
                HomepageAssetVersionKey.of(pendingRightsId, pendingRightsVerId), HomepageRightsStatus.PENDING_RIGHTS,
                HomepageAssetVersionKey.of(videoId, videoVerId), HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED
        ));

        HomepageMediaGatewayAdapter adapter = new HomepageMediaGatewayAdapter(mediaContract, FIXED_CLOCK);
        ListHomepageMediaCandidatesUseCase useCase = new ListHomepageMediaCandidatesUseCase(adapter, rightsRepo);

        List<AdminHomepageMediaCandidateDTO> candidates = useCase.execute("homepage", 24);
        assertThat(candidates).hasSize(5);

        // 1. Eligible Cloudinary PUBLIC ACTIVE IMAGE with version-scoped approval
        AdminHomepageMediaCandidateDTO eligible = candidates.get(0);
        assertThat(eligible.assetId()).isEqualTo(eligibleId);
        assertThat(eligible.currentVersionId()).isEqualTo(eligibleVerId);
        assertThat(eligible.currentVersionNumber()).isEqualTo(1);
        assertThat(eligible.publicDeliveryUrl()).isEqualTo(approvedUrl);
        assertThat(eligible.thumbnailUrl()).isEqualTo(approvedThumb);
        assertThat(eligible.publishEligible()).isTrue();

        // 2. Non-Cloudinary / resolver-rejected raw URL must NOT bypass INT-F11
        AdminHomepageMediaCandidateDTO rawBypass = candidates.get(1);
        assertThat(rawBypass.publicDeliveryUrl()).isNull();
        assertThat(rawBypass.thumbnailUrl()).isNull();
        assertThat(rawBypass.publishEligible()).isFalse();

        // 3. PRIVATE asset cannot become publish-eligible or leak URL
        AdminHomepageMediaCandidateDTO priv = candidates.get(2);
        assertThat(priv.publicDeliveryUrl()).isNull();
        assertThat(priv.publishEligible()).isFalse();

        // 4. Eligible PENDING_RIGHTS image is publish-eligible without manual approval (CLOSE01 Addendum)
        AdminHomepageMediaCandidateDTO pending = candidates.get(3);
        assertThat(pending.rightsStatus()).isEqualTo("PENDING_RIGHTS");
        assertThat(pending.publishEligible()).isTrue();

        // 5. MS08 / decorative VIDEO fails closed and remains flagged protected
        AdminHomepageMediaCandidateDTO video = candidates.get(4);
        assertThat(video.protectedMediaSource()).isTrue();
        assertThat(video.publicDeliveryUrl()).isNull();
        assertThat(video.publishEligible()).isFalse();
    }

    @Test
    @DisplayName("SMOKE-F01-6b: Empty candidate result skips asset inspection and rights lookup cleanly")
    void emptyUseCaseResultSkipsInspectionAndRightsLookup() {
        MediaContract mediaContract = mock(MediaContract.class);
        HomepageMediaRightsRepositoryPort rightsRepo = mock(HomepageMediaRightsRepositoryPort.class);
        when(mediaContract.findActiveAssetsByClientTagKeyset(any())).thenReturn(List.of());

        HomepageMediaGatewayAdapter adapter = new HomepageMediaGatewayAdapter(mediaContract, FIXED_CLOCK);
        ListHomepageMediaCandidatesUseCase useCase = new ListHomepageMediaCandidatesUseCase(adapter, rightsRepo);

        assertThat(useCase.execute("homepage", 24)).isEmpty();
        verify(rightsRepo, never()).findRightsByAssetVersionKeys(anyCollection());
    }
}
