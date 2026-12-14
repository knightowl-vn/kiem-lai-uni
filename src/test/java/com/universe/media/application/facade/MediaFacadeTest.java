package com.universe.media.application.facade;

import com.universe.media.application.asset.ArchiveMediaAssetCommand;
import com.universe.media.application.asset.ArchiveMediaAssetUseCase;
import com.universe.media.application.asset.ChangeMediaVisibilityCommand;
import com.universe.media.application.asset.ChangeMediaVisibilityUseCase;
import com.universe.media.application.asset.DeleteMediaAssetCommand;
import com.universe.media.application.asset.DeleteMediaAssetUseCase;
import com.universe.media.application.asset.GetCurrentMediaAssetVersionSnapshotQuery;
import com.universe.media.application.asset.GetCurrentMediaAssetVersionSnapshotUseCase;
import com.universe.media.application.asset.GetMediaAssetDetailQuery;
import com.universe.media.application.asset.GetMediaAssetDetailUseCase;
import com.universe.media.application.asset.LockAndInspectMediaAssetUseCase;
import com.universe.media.application.asset.LockAndValidateActiveMediaAssetUseCase;
import com.universe.media.application.asset.GetMediaAssetCurrentMetadataQuery;
import com.universe.media.application.asset.GetMediaAssetCurrentMetadataUseCase;
import com.universe.media.application.asset.MediaAssetDetailResult;
import com.universe.media.application.asset.MediaAssetInspectionResult;
import com.universe.media.application.asset.MediaAssetCurrentMetadataResult;
import com.universe.media.application.asset.MediaAssetVersionContentResult;
import com.universe.media.application.asset.MediaAssetVersionSnapshotResult;
import com.universe.media.application.asset.MediaVersionItemResult;
import com.universe.media.application.image.ResolveMediaPublicImageDeliveryUrlUseCase;
import com.universe.media.application.asset.OpenMediaAssetVersionContentQuery;
import com.universe.media.application.asset.OpenMediaAssetVersionContentUseCase;
import com.universe.media.application.asset.RestoreMediaAssetCommand;
import com.universe.media.application.asset.RestoreMediaAssetUseCase;
import com.universe.media.application.asset.UploadMediaAssetCommand;
import com.universe.media.application.asset.UploadMediaAssetResult;
import com.universe.media.application.asset.UploadMediaAssetUseCase;
import com.universe.media.application.asset.UploadMediaAssetVersionCommand;
import com.universe.media.application.asset.UploadMediaAssetVersionConditionalResult;
import com.universe.media.application.asset.UploadMediaAssetVersionConditionalUseCase;
import com.universe.media.application.asset.UploadMediaAssetVersionResult;
import com.universe.media.application.asset.UploadMediaAssetVersionUseCase;
import com.universe.media.application.exceptions.MediaAssetNotFoundException;
import com.universe.media.application.exceptions.MediaAssetVersionNotFoundException;
import com.universe.media.application.hls.AutoPackagingEnqueueResult;
import com.universe.media.application.hls.AutoPackagingEnqueueStatus;
import com.universe.media.application.hls.OptInHlsPackagingEnqueueCoordinator;
import com.universe.media.contracts.dto.ChangeMediaVisibilityRequestDTO;
import com.universe.media.contracts.dto.MediaAssetDetailDTO;
import com.universe.media.contracts.dto.MediaAssetCurrentMetadataDTO;
import com.universe.media.contracts.dto.MediaAssetInspectionDTO;
import com.universe.media.contracts.dto.MediaAssetStatusDTO;
import com.universe.media.contracts.dto.MediaAssetVersionContentDTO;
import com.universe.media.contracts.dto.MediaAssetVersionReferenceDTO;
import com.universe.media.contracts.dto.MediaAssetVersionSnapshotDTO;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.dto.MediaVersionDTO;
import com.universe.media.contracts.dto.MediaVersionUploadOutcome;
import com.universe.media.contracts.dto.MediaVisibilityDTO;
import com.universe.media.contracts.dto.UploadMediaAssetRequestDTO;
import com.universe.media.contracts.dto.UploadMediaAssetResponseDTO;
import com.universe.media.contracts.dto.UploadMediaAssetVersionConditionalResponseDTO;
import com.universe.media.contracts.dto.UploadMediaAssetVersionRequestDTO;
import com.universe.media.contracts.dto.UploadMediaAssetVersionResponseDTO;
import com.universe.media.domain.MediaAssetStatus;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVisibility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class MediaFacadeTest {

    private static final UUID ASSET_ID =
            UUID.fromString("11111111-1111-1111-1111-111111111111");

    private static final UUID VERSION_ID =
            UUID.fromString("22222222-2222-2222-2222-222222222222");

    private static final Instant T1 =
            Instant.parse("2026-09-01T10:00:00Z");

    private static final Instant T2 =
            Instant.parse("2026-09-01T12:00:00Z");

    private static final String VALID_HASH =
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    @Mock
    private GetMediaAssetDetailUseCase getMediaAssetDetailUseCase;

    @Mock
    private GetMediaAssetCurrentMetadataUseCase getMediaAssetCurrentMetadataUseCase;

    @Mock
    private ChangeMediaVisibilityUseCase changeMediaVisibilityUseCase;

    @Mock
    private ArchiveMediaAssetUseCase archiveMediaAssetUseCase;

    @Mock
    private RestoreMediaAssetUseCase restoreMediaAssetUseCase;

    @Mock
    private DeleteMediaAssetUseCase deleteMediaAssetUseCase;

    @Mock
    private UploadMediaAssetUseCase uploadMediaAssetUseCase;

    @Mock
    private UploadMediaAssetVersionUseCase uploadMediaAssetVersionUseCase;

    @Mock
    private com.universe.media.application.variant.GenerateMediaImageVariantUseCase generateMediaImageVariantUseCase;

    @Mock
    private GetCurrentMediaAssetVersionSnapshotUseCase getCurrentMediaAssetVersionSnapshotUseCase;

    @Mock
    private OpenMediaAssetVersionContentUseCase openMediaAssetVersionContentUseCase;

    @Mock
    private com.universe.media.application.asset.AssignMediaAssetClientTagUseCase assignMediaAssetClientTagUseCase;

    @Mock
    private com.universe.media.application.asset.FindActiveMediaAssetsByClientTagKeysetUseCase findActiveMediaAssetsByClientTagKeysetUseCase;

    @Mock
    private UploadMediaAssetVersionConditionalUseCase uploadMediaAssetVersionConditionalUseCase;

    @Mock
    private LockAndValidateActiveMediaAssetUseCase lockAndValidateActiveMediaAssetUseCase;

    @Mock
    private LockAndInspectMediaAssetUseCase lockAndInspectMediaAssetUseCase;

    private MediaFacade facade;

    @BeforeEach
    void setUp() {
        facade = new MediaFacade(
                getMediaAssetDetailUseCase,
                getMediaAssetCurrentMetadataUseCase,
                changeMediaVisibilityUseCase,
                archiveMediaAssetUseCase,
                restoreMediaAssetUseCase,
                deleteMediaAssetUseCase,
                uploadMediaAssetUseCase,
                uploadMediaAssetVersionUseCase,
                generateMediaImageVariantUseCase,
                getCurrentMediaAssetVersionSnapshotUseCase,
                openMediaAssetVersionContentUseCase,
                assignMediaAssetClientTagUseCase,
                findActiveMediaAssetsByClientTagKeysetUseCase,
                uploadMediaAssetVersionConditionalUseCase
        );
    }

    @Test
    @DisplayName("getAssetCurrentMetadata returns only mapped consumer-neutral current metadata")
    void shouldReturnAssetCurrentMetadataWhenFound() {
        when(getMediaAssetCurrentMetadataUseCase.execute(
                new GetMediaAssetCurrentMetadataQuery(ASSET_ID)
        )).thenReturn(new MediaAssetCurrentMetadataResult(
                ASSET_ID,
                MediaAssetStatus.ARCHIVED,
                MediaVisibility.RESTRICTED,
                3
        ));

        Optional<MediaAssetCurrentMetadataDTO> result = facade.getAssetCurrentMetadata(ASSET_ID);

        assertThat(result).contains(new MediaAssetCurrentMetadataDTO(
                ASSET_ID,
                MediaAssetStatusDTO.ARCHIVED,
                MediaVisibilityDTO.RESTRICTED,
                3
        ));
    }

    @Test
    @DisplayName("getAssetCurrentMetadata converts only a missing asset to Optional.empty")
    void shouldReturnEmptyWhenCurrentMetadataAssetIsMissing() {
        when(getMediaAssetCurrentMetadataUseCase.execute(any(GetMediaAssetCurrentMetadataQuery.class)))
                .thenThrow(new MediaAssetNotFoundException(ASSET_ID));

        assertThat(facade.getAssetCurrentMetadata(ASSET_ID)).isEmpty();
    }

    @Test
    @DisplayName("getAssetCurrentMetadata propagates a broken declared current-version reference")
    void shouldPropagateMissingDeclaredCurrentVersionForCurrentMetadata() {
        MediaAssetVersionNotFoundException failure = new MediaAssetVersionNotFoundException(ASSET_ID, 2);
        when(getMediaAssetCurrentMetadataUseCase.execute(any(GetMediaAssetCurrentMetadataQuery.class)))
                .thenThrow(failure);

        assertThatThrownBy(() -> facade.getAssetCurrentMetadata(ASSET_ID)).isSameAs(failure);
    }

    @Test
    @DisplayName("getAssetDetail returns mapped MediaAssetDetailDTO with contract DTO types when asset is found")
    void shouldReturnAssetDetailWhenFound() {
        MediaVersionItemResult versionItem = new MediaVersionItemResult(
                VERSION_ID,
                ASSET_ID,
                1,
                "local",
                "objects/novel-cover",
                "https://cdn.universe.com/covers/novel.webp",
                VALID_HASH,
                "image/webp",
                2048L,
                "novel.webp",
                T1
        );

        MediaAssetDetailResult appResult = new MediaAssetDetailResult(
                ASSET_ID,
                MediaType.IMAGE,
                MediaVisibility.PUBLIC,
                MediaAssetStatus.ACTIVE,
                1,
                T1,
                T2,
                versionItem
        );

        when(getMediaAssetDetailUseCase.execute(new GetMediaAssetDetailQuery(ASSET_ID)))
                .thenReturn(appResult);

        Optional<MediaAssetDetailDTO> optDetail = facade.getAssetDetail(ASSET_ID);

        assertThat(optDetail).isPresent();
        MediaAssetDetailDTO detail = optDetail.get();
        assertThat(detail.id()).isEqualTo(ASSET_ID);
        assertThat(detail.mediaType()).isEqualTo(MediaTypeDTO.IMAGE);
        assertThat(detail.visibility()).isEqualTo(MediaVisibilityDTO.PUBLIC);
        assertThat(detail.status()).isEqualTo(MediaAssetStatusDTO.ACTIVE);
        assertThat(detail.currentVersionNumber()).isEqualTo(1);
        assertThat(detail.createdAt()).isEqualTo(T1);
        assertThat(detail.updatedAt()).isEqualTo(T2);

        MediaVersionDTO versionDto = detail.currentVersion();
        assertThat(versionDto).isNotNull();
        assertThat(versionDto.id()).isEqualTo(VERSION_ID);
        assertThat(versionDto.assetId()).isEqualTo(ASSET_ID);
        assertThat(versionDto.versionNumber()).isEqualTo(1);
        assertThat(versionDto.publicUrl()).isEqualTo("https://cdn.universe.com/covers/novel.webp");
        assertThat(versionDto.mimeType()).isEqualTo("image/webp");
        assertThat(versionDto.sizeBytes()).isEqualTo(2048L);
        assertThat(versionDto.originalFilename()).isEqualTo("novel.webp");
        assertThat(versionDto.createdAt()).isEqualTo(T1);
    }

    @Test
    @DisplayName("getAssetDetail returns Optional.empty() when asset is not found")
    void shouldReturnEmptyWhenAssetNotFound() {
        when(getMediaAssetDetailUseCase.execute(any(GetMediaAssetDetailQuery.class)))
                .thenThrow(new MediaAssetNotFoundException(ASSET_ID));

        Optional<MediaAssetDetailDTO> optDetail = facade.getAssetDetail(ASSET_ID);

        assertThat(optDetail).isEmpty();
    }

    @Test
    @DisplayName("getAssetDetail fails fast on null assetId and does not invoke use case")
    void shouldFailFastOnNullAssetId() {
        assertThatThrownBy(() -> facade.getAssetDetail(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("Asset ID cannot be null.");

        verifyNoInteractions(getMediaAssetDetailUseCase);
    }

    @Test
    @DisplayName("getAssetDetail propagates MediaAssetVersionNotFoundException as data integrity failure")
    void shouldPropagateDataIntegrityExceptionWhenCurrentVersionMissing() {
        when(getMediaAssetDetailUseCase.execute(any(GetMediaAssetDetailQuery.class)))
                .thenThrow(new MediaAssetVersionNotFoundException(ASSET_ID, 1));

        assertThatThrownBy(() -> facade.getAssetDetail(ASSET_ID))
                .isInstanceOf(MediaAssetVersionNotFoundException.class)
                .hasMessageContaining(ASSET_ID.toString());
    }

    @Test
    @DisplayName("getCurrentVersionSnapshot returns mapped MediaAssetVersionSnapshotDTO when asset is found")
    void shouldReturnCurrentVersionSnapshotWhenFound() {
        MediaAssetVersionSnapshotResult appResult = new MediaAssetVersionSnapshotResult(
                ASSET_ID,
                2,
                VALID_HASH,
                "audio/mpeg",
                4096L,
                "chapter.mp3"
        );

        when(getCurrentMediaAssetVersionSnapshotUseCase.execute(
                new GetCurrentMediaAssetVersionSnapshotQuery(ASSET_ID)
        )).thenReturn(appResult);

        Optional<MediaAssetVersionSnapshotDTO> optSnapshot = facade.getCurrentVersionSnapshot(ASSET_ID);

        assertThat(optSnapshot).isPresent();
        MediaAssetVersionSnapshotDTO snapshot = optSnapshot.get();
        assertThat(snapshot.assetId()).isEqualTo(ASSET_ID);
        assertThat(snapshot.versionNumber()).isEqualTo(2);
        assertThat(snapshot.contentHash()).isEqualTo(VALID_HASH);
        assertThat(snapshot.mimeType()).isEqualTo("audio/mpeg");
        assertThat(snapshot.sizeBytes()).isEqualTo(4096L);
        assertThat(snapshot.originalFilename()).isEqualTo("chapter.mp3");
    }

    @Test
    @DisplayName("getCurrentVersionSnapshot returns Optional.empty() when asset is not found")
    void shouldReturnEmptyWhenSnapshotAssetNotFound() {
        when(getCurrentMediaAssetVersionSnapshotUseCase.execute(any(GetCurrentMediaAssetVersionSnapshotQuery.class)))
                .thenThrow(new MediaAssetNotFoundException(ASSET_ID));

        Optional<MediaAssetVersionSnapshotDTO> optSnapshot = facade.getCurrentVersionSnapshot(ASSET_ID);

        assertThat(optSnapshot).isEmpty();
    }

    @Test
    @DisplayName("openVersionContent delegates exact reference and returns content DTO")
    void shouldOpenVersionContent() {
        ByteArrayInputStream stream = new ByteArrayInputStream(new byte[]{1, 2, 3});
        MediaAssetVersionContentResult appResult = new MediaAssetVersionContentResult(
                ASSET_ID,
                2,
                VALID_HASH,
                "audio/mpeg",
                4096L,
                stream
        );
        MediaAssetVersionReferenceDTO reference = new MediaAssetVersionReferenceDTO(
                ASSET_ID,
                2,
                VALID_HASH
        );

        when(openMediaAssetVersionContentUseCase.execute(any(OpenMediaAssetVersionContentQuery.class)))
                .thenReturn(appResult);

        MediaAssetVersionContentDTO content = facade.openVersionContent(reference);

        assertThat(content.assetId()).isEqualTo(ASSET_ID);
        assertThat(content.versionNumber()).isEqualTo(2);
        assertThat(content.contentHash()).isEqualTo(VALID_HASH);
        assertThat(content.mimeType()).isEqualTo("audio/mpeg");
        assertThat(content.sizeBytes()).isEqualTo(4096L);
        assertThat(content.content()).isSameAs(stream);

        ArgumentCaptor<OpenMediaAssetVersionContentQuery> captor =
                ArgumentCaptor.forClass(OpenMediaAssetVersionContentQuery.class);
        verify(openMediaAssetVersionContentUseCase).execute(captor.capture());
        assertThat(captor.getValue().assetId()).isEqualTo(ASSET_ID);
        assertThat(captor.getValue().versionNumber()).isEqualTo(2);
        assertThat(captor.getValue().contentHash()).isEqualTo(VALID_HASH);
    }

    @Test
    @DisplayName("changeVisibility delegates with mapped command converting MediaVisibilityDTO to domain MediaVisibility")
    void shouldDelegateChangeVisibility() {
        ChangeMediaVisibilityRequestDTO request =
                new ChangeMediaVisibilityRequestDTO(ASSET_ID, MediaVisibilityDTO.RESTRICTED);

        facade.changeVisibility(request);

        ArgumentCaptor<ChangeMediaVisibilityCommand> captor =
                ArgumentCaptor.forClass(ChangeMediaVisibilityCommand.class);
        verify(changeMediaVisibilityUseCase).execute(captor.capture());

        ChangeMediaVisibilityCommand cmd = captor.getValue();
        assertThat(cmd.assetId()).isEqualTo(ASSET_ID);
        assertThat(cmd.newVisibility()).isEqualTo(MediaVisibility.RESTRICTED);
    }

    @Test
    @DisplayName("archive delegates to ArchiveMediaAssetUseCase")
    void shouldDelegateArchive() {
        facade.archive(ASSET_ID);

        ArgumentCaptor<ArchiveMediaAssetCommand> captor =
                ArgumentCaptor.forClass(ArchiveMediaAssetCommand.class);
        verify(archiveMediaAssetUseCase).execute(captor.capture());

        assertThat(captor.getValue().assetId()).isEqualTo(ASSET_ID);
    }

    @Test
    @DisplayName("restore delegates to RestoreMediaAssetUseCase")
    void shouldDelegateRestore() {
        facade.restore(ASSET_ID);

        ArgumentCaptor<RestoreMediaAssetCommand> captor =
                ArgumentCaptor.forClass(RestoreMediaAssetCommand.class);
        verify(restoreMediaAssetUseCase).execute(captor.capture());

        assertThat(captor.getValue().assetId()).isEqualTo(ASSET_ID);
    }

    @Test
    @DisplayName("delete delegates to DeleteMediaAssetUseCase")
    void shouldDelegateDelete() {
        facade.delete(ASSET_ID);

        ArgumentCaptor<DeleteMediaAssetCommand> captor =
                ArgumentCaptor.forClass(DeleteMediaAssetCommand.class);
        verify(deleteMediaAssetUseCase).execute(captor.capture());

        assertThat(captor.getValue().assetId()).isEqualTo(ASSET_ID);
    }

    @Test
    @DisplayName("uploadAsset maps request DTO (with contract enums) to command (with domain enums) and returns response DTO")
    void shouldDelegateUploadAsset() {
        java.io.InputStream in = new java.io.ByteArrayInputStream("data".getBytes());
        UploadMediaAssetRequestDTO request = new UploadMediaAssetRequestDTO(
                in,
                4L,
                "image/webp",
                MediaTypeDTO.IMAGE,
                MediaVisibilityDTO.PUBLIC,
                "banner.webp"
        );

        UploadMediaAssetResult appResult = new UploadMediaAssetResult(
                ASSET_ID,
                VERSION_ID,
                1,
                MediaType.IMAGE,
                MediaVisibility.PUBLIC,
                MediaAssetStatus.ACTIVE,
                T1
        );

        when(uploadMediaAssetUseCase.execute(any(UploadMediaAssetCommand.class)))
                .thenReturn(appResult);

        UploadMediaAssetResponseDTO response = facade.uploadAsset(request);

        assertThat(response).isNotNull();
        assertThat(response.assetId()).isEqualTo(ASSET_ID);
        assertThat(response.isConfirmedNewlyAllocated()).isTrue();

        ArgumentCaptor<UploadMediaAssetCommand> captor =
                ArgumentCaptor.forClass(UploadMediaAssetCommand.class);
        verify(uploadMediaAssetUseCase).execute(captor.capture());

        UploadMediaAssetCommand cmd = captor.getValue();
        assertThat(cmd.content()).isSameAs(in);
        assertThat(cmd.sizeBytes()).isEqualTo(4L);
        assertThat(cmd.mimeType()).isEqualTo("image/webp");
        assertThat(cmd.mediaType()).isEqualTo(MediaType.IMAGE);
        assertThat(cmd.visibility()).isEqualTo(MediaVisibility.PUBLIC);
        assertThat(cmd.originalFilename()).isEqualTo("banner.webp");
    }

    @Test
    @DisplayName("uploadAsset fails fast on null request DTO")
    void shouldFailFastOnNullUploadAssetRequest() {
        assertThatThrownBy(() -> facade.uploadAsset(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("UploadMediaAssetRequestDTO cannot be null.");

        verifyNoInteractions(uploadMediaAssetUseCase);
    }

    @Test
    @DisplayName("uploadVersion maps request DTO to command and returns minimal response DTO")
    void shouldDelegateUploadVersion() {
        java.io.InputStream in = new java.io.ByteArrayInputStream("v2 data".getBytes());
        UploadMediaAssetVersionRequestDTO request = new UploadMediaAssetVersionRequestDTO(
                ASSET_ID,
                in,
                7L,
                "image/webp",
                "banner_v2.webp"
        );

        UploadMediaAssetVersionResult appResult = new UploadMediaAssetVersionResult(
                ASSET_ID,
                VERSION_ID,
                2,
                T2
        );

        when(uploadMediaAssetVersionUseCase.execute(any(UploadMediaAssetVersionCommand.class)))
                .thenReturn(appResult);

        UploadMediaAssetVersionResponseDTO response = facade.uploadVersion(request);

        assertThat(response).isNotNull();
        assertThat(response.assetId()).isEqualTo(ASSET_ID);
        assertThat(response.versionNumber()).isEqualTo(2);

        ArgumentCaptor<UploadMediaAssetVersionCommand> captor =
                ArgumentCaptor.forClass(UploadMediaAssetVersionCommand.class);
        verify(uploadMediaAssetVersionUseCase).execute(captor.capture());

        UploadMediaAssetVersionCommand cmd = captor.getValue();
        assertThat(cmd.assetId()).isEqualTo(ASSET_ID);
        assertThat(cmd.content()).isSameAs(in);
        assertThat(cmd.sizeBytes()).isEqualTo(7L);
        assertThat(cmd.mimeType()).isEqualTo("image/webp");
        assertThat(cmd.originalFilename()).isEqualTo("banner_v2.webp");
    }

    @Test
    @DisplayName("uploadVersion fails fast on null request DTO")
    void shouldFailFastOnNullUploadVersionRequest() {
        assertThatThrownBy(() -> facade.uploadVersion(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("UploadMediaAssetVersionRequestDTO cannot be null.");

        verifyNoInteractions(uploadMediaAssetVersionUseCase);
    }

    @Test
    @DisplayName("uploadVersionIfContentChanged maps request DTO to command and returns UNCHANGED response")
    void shouldDelegateUploadVersionIfContentChangedUnchanged() {
        java.io.InputStream in = new java.io.ByteArrayInputStream("identical data".getBytes());
        UploadMediaAssetVersionRequestDTO request = new UploadMediaAssetVersionRequestDTO(
                ASSET_ID,
                in,
                14L,
                "image/webp",
                "cover.webp"
        );

        UploadMediaAssetVersionConditionalResult appResult =
                UploadMediaAssetVersionConditionalResult.unchanged(ASSET_ID, 2);

        when(uploadMediaAssetVersionConditionalUseCase.execute(any(UploadMediaAssetVersionCommand.class)))
                .thenReturn(appResult);

        UploadMediaAssetVersionConditionalResponseDTO response = facade.uploadVersionIfContentChanged(request);

        assertThat(response).isNotNull();
        assertThat(response.assetId()).isEqualTo(ASSET_ID);
        assertThat(response.versionNumber()).isEqualTo(2);
        assertThat(response.outcome()).isEqualTo(MediaVersionUploadOutcome.UNCHANGED);

        ArgumentCaptor<UploadMediaAssetVersionCommand> captor =
                ArgumentCaptor.forClass(UploadMediaAssetVersionCommand.class);
        verify(uploadMediaAssetVersionConditionalUseCase).execute(captor.capture());

        UploadMediaAssetVersionCommand cmd = captor.getValue();
        assertThat(cmd.assetId()).isEqualTo(ASSET_ID);
        assertThat(cmd.content()).isSameAs(in);
        assertThat(cmd.sizeBytes()).isEqualTo(14L);
        assertThat(cmd.mimeType()).isEqualTo("image/webp");
        assertThat(cmd.originalFilename()).isEqualTo("cover.webp");
    }

    @Test
    @DisplayName("uploadVersionIfContentChanged maps request DTO to command and returns VERSION_CREATED response")
    void shouldDelegateUploadVersionIfContentChangedVersionCreated() {
        java.io.InputStream in = new java.io.ByteArrayInputStream("new data".getBytes());
        UploadMediaAssetVersionRequestDTO request = new UploadMediaAssetVersionRequestDTO(
                ASSET_ID,
                in,
                8L,
                "image/jpeg",
                "cover_new.jpg"
        );

        UploadMediaAssetVersionConditionalResult appResult =
                UploadMediaAssetVersionConditionalResult.versionCreated(ASSET_ID, VERSION_ID, 3, T2);

        when(uploadMediaAssetVersionConditionalUseCase.execute(any(UploadMediaAssetVersionCommand.class)))
                .thenReturn(appResult);

        UploadMediaAssetVersionConditionalResponseDTO response = facade.uploadVersionIfContentChanged(request);

        assertThat(response).isNotNull();
        assertThat(response.assetId()).isEqualTo(ASSET_ID);
        assertThat(response.versionNumber()).isEqualTo(3);
        assertThat(response.outcome()).isEqualTo(MediaVersionUploadOutcome.VERSION_CREATED);
    }

    @Test
    @DisplayName("uploadVersionIfContentChanged fails fast on null request DTO")
    void shouldFailFastOnNullUploadVersionIfContentChangedRequest() {
        assertThatThrownBy(() -> facade.uploadVersionIfContentChanged(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("UploadMediaAssetVersionRequestDTO cannot be null.");

        verifyNoInteractions(uploadMediaAssetVersionConditionalUseCase);
    }

    @Test
    @DisplayName("generateImageVariant delegates with mapped command")
    void shouldDelegateGenerateImageVariant() {
        com.universe.media.contracts.dto.GenerateImageVariantRequestDTO request =
                new com.universe.media.contracts.dto.GenerateImageVariantRequestDTO(ASSET_ID, 300);

        UUID variantId = UUID.randomUUID();
        com.universe.media.application.variant.GenerateMediaImageVariantResult appResult =
                new com.universe.media.application.variant.GenerateMediaImageVariantResult(
                        variantId,
                        ASSET_ID,
                        VERSION_ID,
                        1,
                        "w300",
                        300,
                        "image/jpeg",
                        15000L,
                        300,
                        450,
                        T1
                );

        when(generateMediaImageVariantUseCase.execute(any(com.universe.media.application.variant.GenerateMediaImageVariantCommand.class)))
                .thenReturn(appResult);

        facade.generateImageVariant(request);

        ArgumentCaptor<com.universe.media.application.variant.GenerateMediaImageVariantCommand> captor =
                ArgumentCaptor.forClass(com.universe.media.application.variant.GenerateMediaImageVariantCommand.class);
        verify(generateMediaImageVariantUseCase).execute(captor.capture());

        com.universe.media.application.variant.GenerateMediaImageVariantCommand cmd = captor.getValue();
        assertThat(cmd.assetId()).isEqualTo(ASSET_ID);
        assertThat(cmd.spec().targetWidth()).isEqualTo(300);
    }

    @Test
    @DisplayName("generateImageVariant fails fast on null request DTO")
    void shouldFailFastOnNullGenerateImageVariantRequest() {
        assertThatThrownBy(() -> facade.generateImageVariant(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("GenerateImageVariantRequestDTO cannot be null.");

        verifyNoInteractions(generateMediaImageVariantUseCase);
    }

    @Test
    @DisplayName("generateImageVariant fails fast on null mediaAssetId")
    void shouldFailFastOnNullMediaAssetIdInGenerateImageVariantRequest() {
        com.universe.media.contracts.dto.GenerateImageVariantRequestDTO request =
                new com.universe.media.contracts.dto.GenerateImageVariantRequestDTO(null, 300);

        assertThatThrownBy(() -> facade.generateImageVariant(request))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("Media asset ID cannot be null.");

        verifyNoInteractions(generateMediaImageVariantUseCase);
    }

    @Test
    @DisplayName("uploadAsset maps request DTO with clientTag to command")
    void shouldDelegateUploadAssetWithClientTag() {
        java.io.InputStream in = new java.io.ByteArrayInputStream("data".getBytes());
        UploadMediaAssetRequestDTO request = new UploadMediaAssetRequestDTO(
                in,
                4L,
                "image/webp",
                MediaTypeDTO.IMAGE,
                MediaVisibilityDTO.PUBLIC,
                "banner.webp",
                "wiki.article.cover"
        );

        UploadMediaAssetResult appResult = new UploadMediaAssetResult(
                ASSET_ID,
                VERSION_ID,
                1,
                MediaType.IMAGE,
                MediaVisibility.PUBLIC,
                MediaAssetStatus.ACTIVE,
                T1
        );

        when(uploadMediaAssetUseCase.execute(any(UploadMediaAssetCommand.class)))
                .thenReturn(appResult);

        UploadMediaAssetResponseDTO response = facade.uploadAsset(request);

        assertThat(response).isNotNull();
        assertThat(response.assetId()).isEqualTo(ASSET_ID);
        assertThat(response.isConfirmedNewlyAllocated()).isTrue();

        ArgumentCaptor<UploadMediaAssetCommand> captor =
                ArgumentCaptor.forClass(UploadMediaAssetCommand.class);
        verify(uploadMediaAssetUseCase).execute(captor.capture());

        UploadMediaAssetCommand cmd = captor.getValue();
        assertThat(cmd.clientTag()).isEqualTo("wiki.article.cover");
    }

    @Test
    @DisplayName("assignClientTagIfAbsent delegates to AssignMediaAssetClientTagUseCase")
    void shouldDelegateAssignClientTagIfAbsent() {
        facade.assignClientTagIfAbsent(ASSET_ID, "wiki.article.cover");

        ArgumentCaptor<com.universe.media.application.asset.AssignMediaAssetClientTagCommand> captor =
                ArgumentCaptor.forClass(com.universe.media.application.asset.AssignMediaAssetClientTagCommand.class);
        verify(assignMediaAssetClientTagUseCase).execute(captor.capture());

        assertThat(captor.getValue().assetId()).isEqualTo(ASSET_ID);
        assertThat(captor.getValue().clientTag()).isEqualTo("wiki.article.cover");
    }

    @Test
    @DisplayName("findActiveAssetsByClientTagKeyset maps public contract DTO to application query and maps candidates to DTOs")
    void shouldMapPublicDtoToApplicationQueryAndReturnCandidateDtos() {
        com.universe.media.contracts.dto.FindActiveMediaAssetsKeysetQuery publicQuery =
                com.universe.media.contracts.dto.FindActiveMediaAssetsKeysetQuery.nextPage(
                        "wiki.article.cover",
                        T2,
                        T1,
                        ASSET_ID,
                        20
                );
        com.universe.media.application.ports.MediaAssetCandidate candidate =
                new com.universe.media.application.ports.MediaAssetCandidate(ASSET_ID, T1);
        when(findActiveMediaAssetsByClientTagKeysetUseCase.execute(any(com.universe.media.application.asset.FindActiveMediaAssetsKeysetQuery.class)))
                .thenReturn(java.util.List.of(candidate));

        java.util.List<com.universe.media.contracts.dto.MediaAssetCandidateDTO> result =
                facade.findActiveAssetsByClientTagKeyset(publicQuery);

        ArgumentCaptor<com.universe.media.application.asset.FindActiveMediaAssetsKeysetQuery> captor =
                ArgumentCaptor.forClass(com.universe.media.application.asset.FindActiveMediaAssetsKeysetQuery.class);
        verify(findActiveMediaAssetsByClientTagKeysetUseCase).execute(captor.capture());

        com.universe.media.application.asset.FindActiveMediaAssetsKeysetQuery appQuery = captor.getValue();
        assertThat(appQuery.clientTag()).isEqualTo("wiki.article.cover");
        assertThat(appQuery.createdBeforeUpperBound()).isEqualTo(T2);
        assertThat(appQuery.lastCreatedAt()).isEqualTo(T1);
        assertThat(appQuery.lastAssetId()).isEqualTo(ASSET_ID);
        assertThat(appQuery.pageSize()).isEqualTo(20);

        assertThat(result).hasSize(1);
        assertThat(result.get(0).assetId()).isEqualTo(ASSET_ID);
        assertThat(result.get(0).createdAt()).isEqualTo(T1);
    }

    @Test
    @DisplayName("findActiveAssetsByClientTagKeyset fails fast on null query")
    void shouldFailFastOnNullQueryInFindActiveAssetsByClientTagKeyset() {
        assertThatThrownBy(() -> facade.findActiveAssetsByClientTagKeyset(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("FindActiveMediaAssetsKeysetQuery cannot be null.");

        verifyNoInteractions(findActiveMediaAssetsByClientTagKeysetUseCase);
    }

    @Test
    @DisplayName("assignClientTagIfAbsent fails fast on null assetId")
    void shouldFailFastOnNullAssetIdInAssignClientTagIfAbsent() {
        assertThatThrownBy(() -> facade.assignClientTagIfAbsent(null, "wiki.article.cover"))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("Asset ID cannot be null.");

        verifyNoInteractions(assignMediaAssetClientTagUseCase);
    }

    @Test
    @DisplayName("assignClientTagIfAbsent fails fast on null clientTag")
    void shouldFailFastOnNullClientTagInAssignClientTagIfAbsent() {
        assertThatThrownBy(() -> facade.assignClientTagIfAbsent(ASSET_ID, null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("Client tag cannot be null.");

        verifyNoInteractions(assignMediaAssetClientTagUseCase);
    }

    @Test
    @DisplayName("lockAndValidateActiveAsset delegates to LockAndValidateActiveMediaAssetUseCase and maps result")
    void shouldDelegateToLockAndValidateActiveMediaAssetUseCase() {
        MediaFacade facadeWithLock = new MediaFacade(
                getMediaAssetDetailUseCase,
                getMediaAssetCurrentMetadataUseCase,
                changeMediaVisibilityUseCase,
                archiveMediaAssetUseCase,
                restoreMediaAssetUseCase,
                deleteMediaAssetUseCase,
                uploadMediaAssetUseCase,
                uploadMediaAssetVersionUseCase,
                generateMediaImageVariantUseCase,
                getCurrentMediaAssetVersionSnapshotUseCase,
                openMediaAssetVersionContentUseCase,
                assignMediaAssetClientTagUseCase,
                findActiveMediaAssetsByClientTagKeysetUseCase,
                uploadMediaAssetVersionConditionalUseCase,
                lockAndValidateActiveMediaAssetUseCase
        );

        MediaVersionItemResult versionItem = new MediaVersionItemResult(
                VERSION_ID, ASSET_ID, 1, "provider", "key", "https://cdn.example.com/video.mp4",
                VALID_HASH, "video/mp4", 1024L, "video.mp4", T1
        );
        MediaAssetDetailResult result = new MediaAssetDetailResult(
                ASSET_ID, MediaType.VIDEO, MediaVisibility.PRIVATE, MediaAssetStatus.ACTIVE,
                1, T1, T2, versionItem
        );
        when(lockAndValidateActiveMediaAssetUseCase.execute(ASSET_ID, MediaType.VIDEO)).thenReturn(result);

        MediaAssetDetailDTO dto = facadeWithLock.lockAndValidateActiveAsset(ASSET_ID, MediaTypeDTO.VIDEO);

        assertThat(dto).isNotNull();
        assertThat(dto.id()).isEqualTo(ASSET_ID);
        assertThat(dto.mediaType()).isEqualTo(MediaTypeDTO.VIDEO);
        assertThat(dto.status()).isEqualTo(MediaAssetStatusDTO.ACTIVE);
        verify(lockAndValidateActiveMediaAssetUseCase).execute(ASSET_ID, MediaType.VIDEO);
    }

    @Test
    @DisplayName("lockAndValidateActiveAsset throws IllegalStateException when use case is not configured")
    void shouldThrowWhenLockAndValidateUseCaseNotConfigured() {
        assertThatThrownBy(() -> facade.lockAndValidateActiveAsset(ASSET_ID, MediaTypeDTO.VIDEO))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("LockAndValidateActiveMediaAssetUseCase is not configured");
    }

    @Test
    @DisplayName("lockAndValidateActiveAsset fails fast on null assetId")
    void shouldFailFastOnNullAssetIdInLockAndValidate() {
        assertThatThrownBy(() -> facade.lockAndValidateActiveAsset(null, MediaTypeDTO.VIDEO))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("Asset ID cannot be null.");
    }

    @Test
    @DisplayName("lockAndInspectAsset delegates to LockAndInspectMediaAssetUseCase and maps result")
    void shouldDelegateToLockAndInspectMediaAssetUseCase() {
        MediaFacade facadeWithInspect = new MediaFacade(
                getMediaAssetDetailUseCase,
                getMediaAssetCurrentMetadataUseCase,
                changeMediaVisibilityUseCase,
                archiveMediaAssetUseCase,
                restoreMediaAssetUseCase,
                deleteMediaAssetUseCase,
                uploadMediaAssetUseCase,
                uploadMediaAssetVersionUseCase,
                generateMediaImageVariantUseCase,
                getCurrentMediaAssetVersionSnapshotUseCase,
                openMediaAssetVersionContentUseCase,
                assignMediaAssetClientTagUseCase,
                findActiveMediaAssetsByClientTagKeysetUseCase,
                uploadMediaAssetVersionConditionalUseCase,
                lockAndValidateActiveMediaAssetUseCase,
                lockAndInspectMediaAssetUseCase
        );

        MediaAssetInspectionResult result = new MediaAssetInspectionResult(
                ASSET_ID, MediaType.VIDEO, MediaVisibility.PRIVATE, MediaAssetStatus.DELETED, 2
        );
        when(lockAndInspectMediaAssetUseCase.execute(ASSET_ID, MediaType.VIDEO)).thenReturn(result);

        MediaAssetInspectionDTO dto = facadeWithInspect.lockAndInspectAsset(ASSET_ID, MediaTypeDTO.VIDEO);

        assertThat(dto).isNotNull();
        assertThat(dto.id()).isEqualTo(ASSET_ID);
        assertThat(dto.mediaType()).isEqualTo(MediaTypeDTO.VIDEO);
        assertThat(dto.status()).isEqualTo(MediaAssetStatusDTO.DELETED);
        assertThat(dto.currentVersionNumber()).isEqualTo(2);
        verify(lockAndInspectMediaAssetUseCase).execute(ASSET_ID, MediaType.VIDEO);
    }

    @Test
    @DisplayName("lockAndInspectAsset fails fast on null assetId")
    void shouldFailFastOnNullAssetIdInLockAndInspect() {
        MediaFacade facadeWithInspect = new MediaFacade(
                getMediaAssetDetailUseCase,
                getMediaAssetCurrentMetadataUseCase,
                changeMediaVisibilityUseCase,
                archiveMediaAssetUseCase,
                restoreMediaAssetUseCase,
                deleteMediaAssetUseCase,
                uploadMediaAssetUseCase,
                uploadMediaAssetVersionUseCase,
                generateMediaImageVariantUseCase,
                getCurrentMediaAssetVersionSnapshotUseCase,
                openMediaAssetVersionContentUseCase,
                assignMediaAssetClientTagUseCase,
                findActiveMediaAssetsByClientTagKeysetUseCase,
                uploadMediaAssetVersionConditionalUseCase,
                lockAndValidateActiveMediaAssetUseCase,
                lockAndInspectMediaAssetUseCase
        );

        assertThatThrownBy(() -> facadeWithInspect.lockAndInspectAsset(null, MediaTypeDTO.VIDEO))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("Asset ID cannot be null.");
    }

    @Test
    @DisplayName("resolvePublicImageDeliveryUrl returns empty when use case is null")
    void shouldReturnEmptyWhenResolveUseCaseIsNull() {
        Optional<String> resultByWidth = facade.resolvePublicImageDeliveryUrl(ASSET_ID, 600);
        Optional<String> resultByKey = facade.resolvePublicImageDeliveryUrl(ASSET_ID, "w600");

        assertThat(resultByWidth).isEmpty();
        assertThat(resultByKey).isEmpty();
    }

    @Test
    @DisplayName("resolvePublicImageDeliveryUrl delegates to use case when configured")
    void shouldDelegateToResolveUseCaseWhenConfigured() {
        com.universe.media.application.image.ResolveMediaPublicImageDeliveryUrlUseCase mockUseCase =
                mock(com.universe.media.application.image.ResolveMediaPublicImageDeliveryUrlUseCase.class);
        when(mockUseCase.execute(ASSET_ID, 600)).thenReturn(Optional.of("https://res.cloudinary.com/test/w600.jpg"));
        when(mockUseCase.execute(ASSET_ID, "w600")).thenReturn(Optional.of("https://res.cloudinary.com/test/w600.jpg"));
        when(mockUseCase.execute(ASSET_ID, 1200, true)).thenReturn(Optional.of("https://res.cloudinary.com/test/backdrop.jpg"));
        when(mockUseCase.execute(ASSET_ID, "w1200", true)).thenReturn(Optional.of("https://res.cloudinary.com/test/backdrop.jpg"));

        MediaFacade facadeWithResolve = new MediaFacade(
                getMediaAssetDetailUseCase,
                getMediaAssetCurrentMetadataUseCase,
                changeMediaVisibilityUseCase,
                archiveMediaAssetUseCase,
                restoreMediaAssetUseCase,
                deleteMediaAssetUseCase,
                uploadMediaAssetUseCase,
                uploadMediaAssetVersionUseCase,
                generateMediaImageVariantUseCase,
                getCurrentMediaAssetVersionSnapshotUseCase,
                openMediaAssetVersionContentUseCase,
                assignMediaAssetClientTagUseCase,
                findActiveMediaAssetsByClientTagKeysetUseCase,
                uploadMediaAssetVersionConditionalUseCase,
                mockUseCase
        );

        assertThat(facadeWithResolve.resolvePublicImageDeliveryUrl(ASSET_ID, 600))
                .contains("https://res.cloudinary.com/test/w600.jpg");
        assertThat(facadeWithResolve.resolvePublicImageDeliveryUrl(ASSET_ID, "w600"))
                .contains("https://res.cloudinary.com/test/w600.jpg");
        assertThat(facadeWithResolve.resolvePublicImageDeliveryUrl(ASSET_ID, 1200, true))
                .contains("https://res.cloudinary.com/test/backdrop.jpg");
        assertThat(facadeWithResolve.resolvePublicImageDeliveryUrl(ASSET_ID, "w1200", true))
                .contains("https://res.cloudinary.com/test/backdrop.jpg");
    }

    @Test
    @DisplayName("resolvePublicImageDeliveryUrls returns empty map when use case is null")
    void shouldReturnEmptyMapWhenBatchResolveUseCaseIsNull() {
        assertThat(facade.resolvePublicImageDeliveryUrls(List.of(ASSET_ID), 300)).isEmpty();
        assertThat(facade.resolvePublicImageDeliveryUrls(List.of(ASSET_ID), "w300")).isEmpty();
        assertThat(facade.resolvePublicImageDeliveryUrls(List.of(ASSET_ID), 300, true)).isEmpty();
        assertThat(facade.resolvePublicImageDeliveryUrls(List.of(ASSET_ID), "w300", true)).isEmpty();
    }

    @Test
    @DisplayName("resolvePublicImageDeliveryUrls delegates to use case when configured")
    void shouldDelegateBatchToResolveUseCaseWhenConfigured() {
        com.universe.media.application.image.ResolveMediaPublicImageDeliveryUrlUseCase mockUseCase =
                mock(com.universe.media.application.image.ResolveMediaPublicImageDeliveryUrlUseCase.class);
        Map<UUID, String> expectedMap = Map.of(ASSET_ID, "https://res.cloudinary.com/test/w300.jpg");
        when(mockUseCase.executeBatch(List.of(ASSET_ID), 300, false)).thenReturn(expectedMap);
        when(mockUseCase.executeBatch(List.of(ASSET_ID), "w300", false)).thenReturn(expectedMap);
        when(mockUseCase.executeBatch(List.of(ASSET_ID), 300, true)).thenReturn(expectedMap);
        when(mockUseCase.executeBatch(List.of(ASSET_ID), "w300", true)).thenReturn(expectedMap);

        MediaFacade facadeWithResolve = new MediaFacade(
                getMediaAssetDetailUseCase,
                getMediaAssetCurrentMetadataUseCase,
                changeMediaVisibilityUseCase,
                archiveMediaAssetUseCase,
                restoreMediaAssetUseCase,
                deleteMediaAssetUseCase,
                uploadMediaAssetUseCase,
                uploadMediaAssetVersionUseCase,
                generateMediaImageVariantUseCase,
                getCurrentMediaAssetVersionSnapshotUseCase,
                openMediaAssetVersionContentUseCase,
                assignMediaAssetClientTagUseCase,
                findActiveMediaAssetsByClientTagKeysetUseCase,
                uploadMediaAssetVersionConditionalUseCase,
                mockUseCase
        );

        assertThat(facadeWithResolve.resolvePublicImageDeliveryUrls(List.of(ASSET_ID), 300))
                .isEqualTo(expectedMap);
        assertThat(facadeWithResolve.resolvePublicImageDeliveryUrls(List.of(ASSET_ID), "w300"))
                .isEqualTo(expectedMap);
        assertThat(facadeWithResolve.resolvePublicImageDeliveryUrls(List.of(ASSET_ID), 300, true))
                .isEqualTo(expectedMap);
        assertThat(facadeWithResolve.resolvePublicImageDeliveryUrls(List.of(ASSET_ID), "w300", true))
                .isEqualTo(expectedMap);
    }

    @Test
    @DisplayName("restore invokes post-commit opt-in HLS enqueue coordinator after RestoreMediaAssetUseCase commits and isolates enqueue exceptions")
    void shouldInvokeCoordinatorAfterRestoreAndIsolateEnqueueExceptions() {
        OptInHlsPackagingEnqueueCoordinator coordinator = mock(OptInHlsPackagingEnqueueCoordinator.class);
        when(coordinator.enqueueRestoredCurrentVersionIfEnabledSafely(ASSET_ID))
                .thenReturn(AutoPackagingEnqueueResult.skipped(AutoPackagingEnqueueStatus.SKIPPED_DISABLED));

        MediaFacade facadeWithCoordinator = new MediaFacade(
                getMediaAssetDetailUseCase,
                getMediaAssetCurrentMetadataUseCase,
                changeMediaVisibilityUseCase,
                archiveMediaAssetUseCase,
                restoreMediaAssetUseCase,
                deleteMediaAssetUseCase,
                uploadMediaAssetUseCase,
                uploadMediaAssetVersionUseCase,
                generateMediaImageVariantUseCase,
                getCurrentMediaAssetVersionSnapshotUseCase,
                openMediaAssetVersionContentUseCase,
                assignMediaAssetClientTagUseCase,
                findActiveMediaAssetsByClientTagKeysetUseCase,
                uploadMediaAssetVersionConditionalUseCase,
                lockAndValidateActiveMediaAssetUseCase,
                lockAndInspectMediaAssetUseCase,
                coordinator,
                null,
                null,
                null
        );

        facadeWithCoordinator.restore(ASSET_ID);
        verify(restoreMediaAssetUseCase).execute(new RestoreMediaAssetCommand(ASSET_ID));
        verify(coordinator).enqueueRestoredCurrentVersionIfEnabledSafely(ASSET_ID);
    }

    @Test
    @DisplayName("restore does not invoke opt-in HLS enqueue coordinator when RestoreMediaAssetUseCase throws")
    void shouldNotInvokeCoordinatorWhenRestoreThrows() {
        OptInHlsPackagingEnqueueCoordinator coordinator = mock(OptInHlsPackagingEnqueueCoordinator.class);
        org.mockito.Mockito.doThrow(new MediaAssetNotFoundException(ASSET_ID))
                .when(restoreMediaAssetUseCase).execute(new RestoreMediaAssetCommand(ASSET_ID));

        MediaFacade facadeWithCoordinator = new MediaFacade(
                getMediaAssetDetailUseCase,
                getMediaAssetCurrentMetadataUseCase,
                changeMediaVisibilityUseCase,
                archiveMediaAssetUseCase,
                restoreMediaAssetUseCase,
                deleteMediaAssetUseCase,
                uploadMediaAssetUseCase,
                uploadMediaAssetVersionUseCase,
                generateMediaImageVariantUseCase,
                getCurrentMediaAssetVersionSnapshotUseCase,
                openMediaAssetVersionContentUseCase,
                assignMediaAssetClientTagUseCase,
                findActiveMediaAssetsByClientTagKeysetUseCase,
                uploadMediaAssetVersionConditionalUseCase,
                lockAndValidateActiveMediaAssetUseCase,
                lockAndInspectMediaAssetUseCase,
                coordinator,
                null,
                null,
                null
        );

        assertThatThrownBy(() -> facadeWithCoordinator.restore(ASSET_ID))
                .isInstanceOf(MediaAssetNotFoundException.class);
        verifyNoInteractions(coordinator);
    }
}
