package com.universe.screen.infrastructure.media;

import com.universe.media.application.asset.GetMediaAssetContentQuery;
import com.universe.media.application.asset.GetMediaAssetContentUseCase;
import com.universe.media.application.exceptions.MediaAssetNotFoundException;
import com.universe.media.application.ports.MediaAssetContentDeliveryQueryPort;
import com.universe.media.application.ports.MediaAssetContentDeliveryQueryPort.MediaAssetContentDeliverySnapshot;
import com.universe.media.application.ports.storage.BinaryStoragePort;
import com.universe.media.application.ports.storage.StorageProviderResolverPort;
import com.universe.media.application.variant.GetMediaImageVariantContentUseCase;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.dto.MediaVisibilityDTO;
import com.universe.media.contracts.dto.UploadMediaAssetRequestDTO;
import com.universe.media.contracts.dto.UploadMediaAssetResponseDTO;
import com.universe.media.contracts.interfaces.MediaContract;
import com.universe.media.contracts.interfaces.MediaPublicDeliveryAuthorizationPort;
import com.universe.media.domain.MediaAssetStatus;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageProviderId;
import com.universe.media.entry.delivery.MediaDeliveryController;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenEntrySubtitleRepositoryPort;
import com.universe.screen.application.ports.ScreenHlsTrackTransitionPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort;
import com.universe.screen.application.usecase.ManageScreenEntryTracksUseCase;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntrySubtitle;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
@DisplayName("CP04-B AUD-26 Always-On Subtitle Security, Visibility Lifecycle & Public Delivery Tests")
class ScreenAud26SubtitleSecurityAndDeliveryTest {

    private static final Instant T0 = Instant.parse("2026-12-08T12:00:00Z");
    private static final String HASH = "a".repeat(64);
    private static final byte[] VTT_BYTES = "WEBVTT\n\n00:00:01.000 --> 00:00:03.000\nXin chao\n"
            .getBytes(StandardCharsets.UTF_8);

    @Mock
    private MediaAssetContentDeliveryQueryPort queryPort;
    @Mock
    private StorageProviderResolverPort storageResolver;
    @Mock
    private BinaryStoragePort binaryStorage;
    @Mock
    private ScreenEntrySubtitleRepositoryPort subtitleRepository;
    @Mock
    private GetMediaImageVariantContentUseCase variantUseCase;

    @Test
    @DisplayName("AUD-26 Layer A: uploadWebVttSubtitleAsset always uploads PRIVATE even for accessMode=PUBLIC")
    void uploadWebVttSubtitleAlwaysStartsPrivate() {
        MediaContract mediaContract = mock(MediaContract.class);
        UUID entryId = UUID.randomUUID();
        UUID createdAssetId = UUID.randomUUID();
        when(mediaContract.uploadAsset(any())).thenReturn(new UploadMediaAssetResponseDTO(createdAssetId));

        ScreenTrackMediaContractAdapter adapter = new ScreenTrackMediaContractAdapter(mediaContract);
        UUID assetId = adapter.uploadWebVttSubtitleAsset(
                new ByteArrayInputStream(VTT_BYTES), VTT_BYTES.length, "vi.vtt", ScreenTrackAccessMode.PUBLIC, entryId
        );

        assertThat(assetId).isEqualTo(createdAssetId);
        ArgumentCaptor<UploadMediaAssetRequestDTO> captor = ArgumentCaptor.forClass(UploadMediaAssetRequestDTO.class);
        verify(mediaContract).uploadAsset(captor.capture());
        assertThat(captor.getValue().mediaType()).isEqualTo(MediaTypeDTO.DOCUMENT);
        assertThat(captor.getValue().visibility()).isEqualTo(MediaVisibilityDTO.PRIVATE);
        assertThat(captor.getValue().clientTag()).isEqualTo("screen.subtitle:" + entryId);
    }

    @Test
    @DisplayName("AUD-26 Layer A: publishSubtitle promotes to PUBLIC on published entry/title, archiveSubtitle preserves shared ref until last eligible ref is gone, replaceSubtitleFile rejects ARCHIVED")
    void subtitleLifecycleEnforcesReferenceAwareVisibilityAndRejectsArchivedReplace() {
        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ScreenEntryAudioTrackRepositoryPort audioRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
        ScreenEntrySubtitleRepositoryPort subRepo = mock(ScreenEntrySubtitleRepositoryPort.class);
        ScreenTrackMediaContractPort trackMediaPort = mock(ScreenTrackMediaContractPort.class);
        ScreenHlsTrackTransitionPort transitionPort = mock(ScreenHlsTrackTransitionPort.class);

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID subId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();

        ScreenTitle title = ScreenTitle.createDraft(titleId, "t", "Title", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, T0);
        title.publish(T0);
        ScreenEntry entry = ScreenEntry.createDraft(entryId, titleId, "ep-1", ScreenEntryType.EPISODE, 1, "Ep 1", T0);
        entry.publish(T0);
        ScreenEntrySubtitle sub = ScreenEntrySubtitle.createDraft(
                subId, entryId, assetId, "vi", "Tiếng Việt", ScreenTrackAccessMode.PUBLIC, true, 0, T0
        );

        when(titleRepo.findById(titleId)).thenReturn(Optional.of(title));
        when(entryRepo.findById(entryId)).thenReturn(Optional.of(entry));
        when(titleRepo.findStatusByIdForShare(titleId)).thenReturn(Optional.of(title.getStatus()));
        when(entryRepo.findByIdForUpdate(entryId)).thenReturn(Optional.of(entry));
        when(subRepo.findByIdForUpdate(subId)).thenReturn(Optional.of(sub));
        when(subRepo.save(any(ScreenEntrySubtitle.class))).thenAnswer(inv -> inv.getArgument(0));

        ManageScreenEntryTracksUseCase useCase = new ManageScreenEntryTracksUseCase(
                titleRepo, entryRepo, audioRepo, subRepo, trackMediaPort, transitionPort
        );

        // 1. Publish on PUBLISHED title+entry -> promotes asset to PUBLIC
        when(subRepo.hasEligiblePublicReferenceForShare(assetId)).thenReturn(true);
        useCase.publishSubtitle(titleId, entryId, subId);
        verify(trackMediaPort).changeSubtitleAssetVisibility(assetId, true);

        // 2. Archive when ANOTHER eligible public ref still exists (hasEligible=true) -> must NOT demote!
        when(subRepo.hasEligiblePublicReferenceForShare(assetId)).thenReturn(true);
        useCase.archiveSubtitle(titleId, entryId, subId);
        verify(trackMediaPort, never()).changeSubtitleAssetVisibility(assetId, false);

        // 3. Replace file on ARCHIVED subtitle -> rejected cleanly
        when(subRepo.findById(subId)).thenReturn(Optional.of(sub));
        assertThatThrownBy(() -> useCase.replaceSubtitleFile(
                titleId, entryId, subId, new ByteArrayInputStream(VTT_BYTES), VTT_BYTES.length, "text/vtt", "new.vtt"
        )).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("AUD-26 Layer B: Eligible PUBLISHED PUBLIC subtitle serves 200 with private/no-store + nosniff + no-referrer, ignores If-None-Match (no 304), and blocks 302 publicUrl redirect")
    void eligiblePublishedPublicSubtitleServedWithStrictNoStoreHeadersAndNoRedirectOr304() throws Exception {
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        MediaAssetContentDeliverySnapshot snapshot = new MediaAssetContentDeliverySnapshot(
                assetId, MediaAssetStatus.ACTIVE, MediaVisibility.PUBLIC, 1,
                versionId, assetId, 1, "r2", "objects/screen/subtitles/ep1.vtt",
                "https://cdn.example.com/public-bypass/ep1.vtt", // even if publicUrl exists, MUST NOT redirect!
                HASH, "text/vtt", (long) VTT_BYTES.length,
                MediaType.DOCUMENT, "screen.subtitle:" + UUID.randomUUID(), "vi.vtt"
        );
        when(queryPort.findByAssetId(assetId)).thenReturn(Optional.of(snapshot));
        when(subtitleRepository.findSubtitleIdsBySubtitleMediaAssetId(assetId)).thenReturn(List.of(UUID.randomUUID()));
        when(subtitleRepository.hasEligiblePublicReference(assetId)).thenReturn(true);
        when(storageResolver.resolve(StorageProviderId.of("r2"))).thenReturn(binaryStorage);
        when(binaryStorage.open(StorageKey.of("objects/screen/subtitles/ep1.vtt")))
                .thenAnswer(inv -> new ByteArrayInputStream(VTT_BYTES));

        ScreenSubtitlePublicDeliveryAuthorizationAdapter authz =
                new ScreenSubtitlePublicDeliveryAuthorizationAdapter(subtitleRepository);
        GetMediaAssetContentUseCase useCase = new GetMediaAssetContentUseCase(queryPort, storageResolver, List.of(authz));
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new MediaDeliveryController(useCase, variantUseCase)).build();

        // Full GET with matching If-None-Match -> MUST return 200 (NEVER 304, NEVER 302) with private, no-store
        MvcResult result = mockMvc.perform(get("/media/assets/{assetId}/content", assetId)
                        .header(HttpHeaders.IF_NONE_MATCH, "\"" + HASH + "\""))
                .andExpect(status().isOk())
                .andExpect(request().asyncStarted())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "private, no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andReturn();

        mockMvc.perform(asyncDispatch(result))
                .andExpect(status().isOk())
                .andExpect(content().bytes(VTT_BYTES));

        // HEAD also succeeds with strict no-store headers and no 302
        mockMvc.perform(head("/media/assets/{assetId}/content", assetId))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "private, no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"));
    }

    @Test
    @DisplayName("AUD-26 Layer B: Ineligible, legacy-PUBLIC, archived, parent-archived, detached, and PRIVATE subtitles fail closed (404) on GET, HEAD, If-None-Match, Range, and If-Range")
    void ineligibleOrLegacyPublicSubtitleDeniedAcrossAllHttpPaths() throws Exception {
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        // Simulates a legacy PUBLIC Screen subtitle whose row is DRAFT/ARCHIVED/detached or parent is archived
        MediaAssetContentDeliverySnapshot legacyPublicSnapshot = new MediaAssetContentDeliverySnapshot(
                assetId, MediaAssetStatus.ACTIVE, MediaVisibility.PUBLIC, 1,
                versionId, assetId, 1, "r2", "objects/screen/subtitles/legacy-draft.vtt",
                "https://cdn.example.com/should-never-redirect.vtt",
                HASH, "text/vtt", (long) VTT_BYTES.length,
                MediaType.DOCUMENT, "screen.subtitle:" + UUID.randomUUID(), "draft.vtt"
        );
        when(queryPort.findByAssetId(assetId)).thenReturn(Optional.of(legacyPublicSnapshot));
        when(subtitleRepository.findSubtitleIdsBySubtitleMediaAssetId(assetId)).thenReturn(List.of(UUID.randomUUID()));
        when(subtitleRepository.hasEligiblePublicReference(assetId)).thenReturn(false);

        ScreenSubtitlePublicDeliveryAuthorizationAdapter authz =
                new ScreenSubtitlePublicDeliveryAuthorizationAdapter(subtitleRepository);
        GetMediaAssetContentUseCase useCase = new GetMediaAssetContentUseCase(queryPort, storageResolver, List.of(authz));
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new MediaDeliveryController(useCase, variantUseCase)).build();

        // GET -> 404
        mockMvc.perform(get("/media/assets/{assetId}/content", assetId))
                .andExpect(status().isNotFound());
        // HEAD -> 404
        mockMvc.perform(head("/media/assets/{assetId}/content", assetId))
                .andExpect(status().isNotFound());
        // Conditional If-None-Match -> 404 (never 304!)
        mockMvc.perform(get("/media/assets/{assetId}/content", assetId)
                        .header(HttpHeaders.IF_NONE_MATCH, "\"" + HASH + "\""))
                .andExpect(status().isNotFound());
        // Range + If-Range -> 404 (never 206 or 416!)
        mockMvc.perform(get("/media/assets/{assetId}/content", assetId)
                        .header(HttpHeaders.RANGE, "bytes=0-10")
                        .header(HttpHeaders.IF_RANGE, "\"" + HASH + "\""))
                .andExpect(status().isNotFound());

        verify(binaryStorage, never()).open(any());
        verify(binaryStorage, never()).openRange(any(), any(Long.class), any(Long.class));
    }

    @Test
    @DisplayName("AUD-26 Layer B: Unrelated non-Screen DOCUMENT stays allowed with standard public cache, while missing authz bean fails closed for DOCUMENT")
    void unrelatedDocumentAllowedWhileMissingAuthzBeanFailsClosed() throws Exception {
        UUID docId = UUID.randomUUID();
        UUID verId = UUID.randomUUID();
        byte[] pdfBytes = "%PDF-1.4\n".getBytes(StandardCharsets.US_ASCII);
        MediaAssetContentDeliverySnapshot nonScreenDoc = new MediaAssetContentDeliverySnapshot(
                docId, MediaAssetStatus.ACTIVE, MediaVisibility.PUBLIC, 1,
                verId, docId, 1, "local", "objects/novel/export.pdf", null,
                HASH, "application/pdf", (long) pdfBytes.length,
                MediaType.DOCUMENT, "novel.export:123", "export.pdf"
        );
        when(queryPort.findByAssetId(docId)).thenReturn(Optional.of(nonScreenDoc));

        // 1. Missing authorization port -> fail-closed 404 for DOCUMENT!
        GetMediaAssetContentUseCase noAuthzUseCase = new GetMediaAssetContentUseCase(queryPort, storageResolver, List.of());
        assertThatThrownBy(() -> noAuthzUseCase.resolveMetadata(new GetMediaAssetContentQuery(docId)))
                .isInstanceOf(MediaAssetNotFoundException.class);

        // 2. With Screen adapter present -> non-Screen DOCUMENT allowed with standard "public, no-cache"
        when(subtitleRepository.findSubtitleIdsBySubtitleMediaAssetId(docId)).thenReturn(List.of());
        when(storageResolver.resolve(StorageProviderId.of("local"))).thenReturn(binaryStorage);
        when(binaryStorage.open(StorageKey.of("objects/novel/export.pdf")))
                .thenReturn(new ByteArrayInputStream(pdfBytes));

        ScreenSubtitlePublicDeliveryAuthorizationAdapter authz =
                new ScreenSubtitlePublicDeliveryAuthorizationAdapter(subtitleRepository);
        GetMediaAssetContentUseCase wiredUseCase = new GetMediaAssetContentUseCase(queryPort, storageResolver, List.of(authz));
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new MediaDeliveryController(wiredUseCase, variantUseCase)).build();

        MvcResult result = mockMvc.perform(get("/media/assets/{assetId}/content", docId))
                .andExpect(status().isOk())
                .andExpect(request().asyncStarted())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "public, no-cache"))
                .andReturn();
        mockMvc.perform(asyncDispatch(result))
                .andExpect(status().isOk())
                .andExpect(content().bytes(pdfBytes));
    }

    @Test
    @DisplayName("AUD-26 Spring wiring: ScreenSubtitlePublicDeliveryAuthorizationAdapter is always active even when staged-replacement.enabled=false")
    void springWiringRegistersSubtitleAuthorizationPortWithFlagDisabled() {
        new ApplicationContextRunner()
                .withPropertyValues("media.hls.local-first.staged-replacement.enabled=false")
                .withUserConfiguration(
                        ScreenSubtitlePublicDeliveryAuthorizationAdapter.class,
                        GetMediaAssetContentUseCase.class
                )
                .withBean(ScreenEntrySubtitleRepositoryPort.class, () -> mock(ScreenEntrySubtitleRepositoryPort.class))
                .withBean(MediaAssetContentDeliveryQueryPort.class, () -> mock(MediaAssetContentDeliveryQueryPort.class))
                .withBean(StorageProviderResolverPort.class, () -> mock(StorageProviderResolverPort.class))
                .run(ctx -> {
                    assertThat(ctx).hasSingleBean(ScreenSubtitlePublicDeliveryAuthorizationAdapter.class);
                    assertThat(ctx).hasSingleBean(MediaPublicDeliveryAuthorizationPort.class);
                    assertThat(ctx).hasSingleBean(GetMediaAssetContentUseCase.class);
                });
    }
}
