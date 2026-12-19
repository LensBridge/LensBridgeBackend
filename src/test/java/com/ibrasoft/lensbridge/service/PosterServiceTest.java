package com.ibrasoft.lensbridge.service;

import com.ibrasoft.lensbridge.dto.board.request.CreatePosterRequest;
import com.ibrasoft.lensbridge.dto.board.request.UpdatePosterRequest;
import com.ibrasoft.lensbridge.exception.ApiResponseException;
import com.ibrasoft.lensbridge.service.agent.ContentChangeNotifier;
import com.ibrasoft.lensbridge.model.board.Audience;
import com.ibrasoft.lensbridge.model.board.Poster;
import com.ibrasoft.lensbridge.repository.sql.PosterRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PosterServiceTest {

    @Mock
    private PosterRepository posterRepository;

    @Mock
    private PublicMediaStorage r2StorageService;

    @Mock
    private ContentChangeNotifier contentChanges;

    @InjectMocks
    private PosterService service;

    @BeforeEach
    void setUp() {
        // The real PublicMediaStorage builds "<public-url>/<key>"; posters keep that URL.
        org.mockito.Mockito.lenient().when(r2StorageService.publicUrlFor(anyString()))
                .thenAnswer(inv -> "https://cdn.example.com/" + inv.getArgument(0));
    }

    private Poster poster(String title) {
        return Poster.builder()
                .id(UUID.randomUUID())
                .title(title)
                .image("https://cdn.example.com/poster-old.png")
                .duration(10)
                .startTime(Instant.now())
                .endTime(Instant.now().plusSeconds(3600))
                .audience(Audience.BOTH)
                .build();
    }

    private MockMultipartFile imageFile() {
        return new MockMultipartFile("file", "pic.png", "image/png", new byte[]{1, 2, 3});
    }

    // ==================== Read paths ====================

    @Test
    void getAllPostersDelegatesToRepositorySortedByStartTimeDesc() {
        List<Poster> expected = List.of(poster("a"), poster("b"));
        when(posterRepository.findAllByOrderByStartTimeDesc()).thenReturn(expected);

        assertThat(service.getAllPosters()).isEqualTo(expected);
    }

    @Test
    void getPosterByIdReturnsPoster() {
        Poster p = poster("a");
        when(posterRepository.findById(p.getId())).thenReturn(Optional.of(p));

        assertThat(service.getPosterById(p.getId())).isSameAs(p);
    }

    @Test
    void getPosterByIdThrowsNotFoundWhenMissing() {
        UUID id = UUID.randomUUID();
        when(posterRepository.findById(id)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.getPosterById(id))
                .isInstanceOf(ApiResponseException.class)
                .satisfies(e -> assertThat(((ApiResponseException) e).getStatus())
                        .isEqualTo(HttpStatus.NOT_FOUND));
    }

    @Test
    void getPostersForAudienceFiltersByAudienceOrBoth() {
        List<Poster> expected = List.of(poster("a"));
        when(posterRepository.findByAudienceOrBoth(Audience.SISTERS)).thenReturn(expected);

        assertThat(service.getPostersForAudience(Audience.SISTERS)).isEqualTo(expected);
    }

    // ==================== createPoster ====================

    @Test
    void createPosterUploadsImageAndPersists() throws IOException {
        CreatePosterRequest request = CreatePosterRequest.builder()
                .title("New")
                .duration(15)
                .startTime(Instant.now())
                .endTime(Instant.now().plusSeconds(7200))
                .audience(Audience.BROTHERS)
                .imageFile(imageFile())
                .build();
        when(r2StorageService.uploadImage(anyString(), any(MultipartFile.class)))
                .thenReturn("poster-key.png");
        when(posterRepository.save(any(Poster.class))).thenAnswer(inv -> inv.getArgument(0));

        Poster created = service.createPoster(request);

        assertThat(created.getTitle()).isEqualTo("New");
        assertThat(created.getImage()).isEqualTo("https://cdn.example.com/poster-key.png");
        assertThat(created.getDuration()).isEqualTo(15);
        assertThat(created.getAudience()).isEqualTo(Audience.BROTHERS);
    }

    @Test
    void createPosterRejectsInvalidDateRange() {
        Instant start = Instant.now();
        CreatePosterRequest request = CreatePosterRequest.builder()
                .title("X")
                .duration(5)
                .startTime(start)
                .endTime(start) // not after start
                .audience(Audience.BOTH)
                .imageFile(imageFile())
                .build();

        assertThatThrownBy(() -> service.createPoster(request))
                .isInstanceOf(ApiResponseException.class)
                .satisfies(e -> assertThat(((ApiResponseException) e).getStatus())
                        .isEqualTo(HttpStatus.BAD_REQUEST));
        verify(posterRepository, never()).save(any());
    }

    @Test
    void createPosterRejectsMissingImage() {
        CreatePosterRequest request = CreatePosterRequest.builder()
                .title("X")
                .duration(5)
                .startTime(Instant.now())
                .endTime(Instant.now().plusSeconds(60))
                .audience(Audience.BOTH)
                .imageFile(new MockMultipartFile("file", new byte[0]))
                .build();

        assertThatThrownBy(() -> service.createPoster(request))
                .isInstanceOf(ApiResponseException.class)
                .satisfies(e -> assertThat(((ApiResponseException) e).getStatus())
                        .isEqualTo(HttpStatus.BAD_REQUEST));
    }

    @Test
    void createPosterRejectsNonImageContentType() {
        CreatePosterRequest request = CreatePosterRequest.builder()
                .title("X")
                .duration(5)
                .startTime(Instant.now())
                .endTime(Instant.now().plusSeconds(60))
                .imageFile(new MockMultipartFile("file", "x.pdf", "application/pdf", new byte[]{1}))
                .audience(Audience.BOTH)
                .build();

        assertThatThrownBy(() -> service.createPoster(request))
                .isInstanceOf(ApiResponseException.class);
    }

    @Test
    void createPosterWrapsUploadIoExceptionAsServerError() throws IOException {
        CreatePosterRequest request = CreatePosterRequest.builder()
                .title("X")
                .duration(5)
                .startTime(Instant.now())
                .endTime(Instant.now().plusSeconds(60))
                .audience(Audience.BOTH)
                .imageFile(imageFile())
                .build();
        when(r2StorageService.uploadImage(anyString(), any(MultipartFile.class)))
                .thenThrow(new IOException("boom"));

        assertThatThrownBy(() -> service.createPoster(request))
                .isInstanceOf(ApiResponseException.class)
                .satisfies(e -> assertThat(((ApiResponseException) e).getStatus())
                        .isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR));
    }

    // ==================== updatePoster ====================

    @Test
    void updatePosterAppliesOnlyNonNullFields() {
        Poster existing = poster("Old");
        when(posterRepository.findById(existing.getId())).thenReturn(Optional.of(existing));
        when(posterRepository.save(any(Poster.class))).thenAnswer(inv -> inv.getArgument(0));

        UpdatePosterRequest request = UpdatePosterRequest.builder()
                .title("Updated")
                .build();

        Poster updated = service.updatePoster(existing.getId(), request);

        assertThat(updated.getTitle()).isEqualTo("Updated");
        assertThat(updated.getDuration()).isEqualTo(10); // unchanged
        assertThat(updated.getAudience()).isEqualTo(Audience.BOTH); // unchanged
    }

    @Test
    void updatePosterThrowsWhenNotFound() {
        UUID id = UUID.randomUUID();
        when(posterRepository.findById(id)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.updatePoster(id, UpdatePosterRequest.builder().build()))
                .isInstanceOf(ApiResponseException.class);
    }

    @Test
    void updatePosterValidatesResultingDateRange() {
        Poster existing = poster("Old");
        Instant start = existing.getStartTime();
        when(posterRepository.findById(existing.getId())).thenReturn(Optional.of(existing));

        UpdatePosterRequest request = UpdatePosterRequest.builder()
                .endTime(start.minusSeconds(10)) // end before start
                .build();

        assertThatThrownBy(() -> service.updatePoster(existing.getId(), request))
                .isInstanceOf(ApiResponseException.class)
                .satisfies(e -> assertThat(((ApiResponseException) e).getStatus())
                        .isEqualTo(HttpStatus.BAD_REQUEST));
        verify(posterRepository, never()).save(any());
    }

    // ==================== updatePosterImage ====================

    @Test
    void updatePosterImageUploadsNewThenDeletesOldByObjectKey() throws IOException {
        Poster existing = poster("Old");
        when(posterRepository.findById(existing.getId())).thenReturn(Optional.of(existing));
        when(r2StorageService.uploadImage(anyString(), any(MultipartFile.class)))
                .thenReturn("new-key.png");
        when(posterRepository.save(any(Poster.class))).thenAnswer(inv -> inv.getArgument(0));
        when(r2StorageService.objectKeyFromPublicUrl("https://cdn.example.com/poster-old.png"))
                .thenReturn("poster-old.png");

        Poster updated = service.updatePosterImage(existing.getId(), imageFile());

        // The key, not the public URL, is what R2 deletes by.
        verify(r2StorageService).deleteObject("poster-old.png");
        assertThat(updated.getImage()).isEqualTo("https://cdn.example.com/new-key.png");
        // Upload and save come before the delete so a failure never leaves a dangling image.
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(r2StorageService, posterRepository);
        order.verify(r2StorageService).uploadImage(anyString(), any(MultipartFile.class));
        order.verify(posterRepository).save(any(Poster.class));
        order.verify(r2StorageService).deleteObject("poster-old.png");
    }

    @Test
    void updatePosterImageKeepsOldImageWhenUploadFails() throws IOException {
        Poster existing = poster("Old");
        when(posterRepository.findById(existing.getId())).thenReturn(Optional.of(existing));
        when(r2StorageService.uploadImage(anyString(), any(MultipartFile.class)))
                .thenThrow(new IOException("r2 down"));

        assertThatThrownBy(() -> service.updatePosterImage(existing.getId(), imageFile()))
                .isInstanceOf(ApiResponseException.class);

        verify(r2StorageService, never()).deleteObject(anyString());
        verify(posterRepository, never()).save(any());
        assertThat(existing.getImage()).isEqualTo("https://cdn.example.com/poster-old.png");
    }

    @Test
    void updatePosterImageStillSucceedsWhenOldImageRemovalFails() throws IOException {
        Poster existing = poster("Old");
        when(posterRepository.findById(existing.getId())).thenReturn(Optional.of(existing));
        when(r2StorageService.uploadImage(anyString(), any(MultipartFile.class)))
                .thenReturn("new-key.png");
        when(posterRepository.save(any(Poster.class))).thenAnswer(inv -> inv.getArgument(0));
        when(r2StorageService.objectKeyFromPublicUrl(anyString())).thenReturn("poster-old.png");
        org.mockito.Mockito.doThrow(new RuntimeException("r2 down"))
                .when(r2StorageService).deleteObject(anyString());

        Poster updated = service.updatePosterImage(existing.getId(), imageFile());

        assertThat(updated.getImage()).isEqualTo("https://cdn.example.com/new-key.png");
    }

    @Test
    void updatePosterImageThrowsWhenNotFound() {
        UUID id = UUID.randomUUID();
        when(posterRepository.findById(id)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.updatePosterImage(id, imageFile()))
                .isInstanceOf(ApiResponseException.class);
    }

    // ==================== deletePoster ====================

    @Test
    void deletePosterRemovesImageAndEntity() {
        Poster existing = poster("Old");
        when(posterRepository.findById(existing.getId())).thenReturn(Optional.of(existing));
        when(r2StorageService.objectKeyFromPublicUrl("https://cdn.example.com/poster-old.png"))
                .thenReturn("poster-old.png");

        service.deletePoster(existing.getId());

        verify(r2StorageService).deleteObject("poster-old.png");
        verify(posterRepository).delete(existing);
    }

    @Test
    void deletePosterStillDeletesEntityWhenImageRemovalFails() {
        Poster existing = poster("Old");
        when(posterRepository.findById(existing.getId())).thenReturn(Optional.of(existing));
        when(r2StorageService.objectKeyFromPublicUrl(anyString())).thenReturn("poster-old.png");
        org.mockito.Mockito.doThrow(new RuntimeException("r2 down"))
                .when(r2StorageService).deleteObject(anyString());

        service.deletePoster(existing.getId());

        verify(posterRepository).delete(existing);
    }

    @Test
    void deletePosterThrowsWhenNotFound() {
        UUID id = UUID.randomUUID();
        when(posterRepository.findById(id)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.deletePoster(id))
                .isInstanceOf(ApiResponseException.class);
    }
}
