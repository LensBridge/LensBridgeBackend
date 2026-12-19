package com.ibrasoft.lensbridge.service;

import com.ibrasoft.lensbridge.dto.upload.response.AdminUploadDto;
import com.ibrasoft.lensbridge.dto.upload.response.ErrorResponse;
import com.ibrasoft.lensbridge.dto.upload.response.UploadDto;
import com.ibrasoft.lensbridge.dto.auth.response.UserStatsResponse;
import com.ibrasoft.lensbridge.exception.ApiResponseException;
import com.ibrasoft.lensbridge.exception.FileProcessingException;
import com.ibrasoft.lensbridge.model.auth.User;
import com.ibrasoft.lensbridge.model.upload.MediaEvent;
import com.ibrasoft.lensbridge.model.upload.Upload;
import com.ibrasoft.lensbridge.model.upload.UploadType;
import com.ibrasoft.lensbridge.repository.upload.UploadRepository;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class UploadService {

    private final UploadRepository uploadRepository;
    private final UserService userService;
    private final EventsService eventsService;
    private final PrivateMediaStorage r2StorageService;

    @Value("${uploads.default-approved:false}")
    private boolean defaultApproved;

    @Value("${uploads.default-featured:false}")
    private boolean defaultFeatured;

    // ── Entity creation ───────────────────────────────────────────────────────

    /**
     * Records a verified upload. If that fails for any reason the object is deleted again: the
     * client is told the upload failed, so nothing would ever reference it.
     *
     * @throws ApiResponseException 404 when the user or event does not exist
     */
    public Upload createUpload(String objectKey, String fileName,
            UUID eventId, String description, String instagramHandle,
            boolean anon, UUID uploadedBy) {
        try {
            User user = userService.findById(uploadedBy)
                    .orElseThrow(() -> new ApiResponseException(HttpStatus.NOT_FOUND,
                            ErrorResponse.of("User not found"), "User not found"));
            MediaEvent mediaEvent = eventsService.getEventById(eventId)
                    .orElseThrow(() -> new ApiResponseException(HttpStatus.NOT_FOUND,
                            ErrorResponse.of("Event not found"), "Event not found"));

            Upload upload = new Upload();
            upload.setFileName(fileName);
            upload.setFileUrl(objectKey);
            upload.setThumbnailUrl(null);
            upload.setUploadDescription(description);
            upload.setInstagramHandle(instagramHandle);
            upload.setUploadedBy(user);
            upload.setMediaEvent(mediaEvent);
            upload.setCreatedDate(Instant.now());
            upload.setApproved(defaultApproved);
            upload.setFeatured(defaultFeatured);
            upload.setAnon(anon);
            upload.setContentType(UploadType.IMAGE);

            uploadRepository.save(upload);
            log.info("Created upload record: {} for object: {}", upload.getUuid(), objectKey);
            return upload;
        } catch (ApiResponseException e) {
            discardObject(objectKey);
            throw e;
        } catch (Exception e) {
            log.error("Failed to create upload record for object: {}", objectKey, e);
            discardObject(objectKey);
            throw new FileProcessingException("Failed to create upload record");
        }
    }

    /** Whether an upload (deleted or not) already points at this object key. */
    public boolean isObjectKeyInUse(String objectKey) {
        return uploadRepository.existsByFileUrl(objectKey);
    }

    private void discardObject(String objectKey) {
        try {
            r2StorageService.deleteObject(objectKey);
        } catch (Exception e) {
            log.warn("Could not delete orphaned object {}: {}", objectKey, e.getMessage());
        }
    }

    // ── Status mutations ──────────────────────────────────────────────────────

    public void approveUpload(UUID uploadId) {
        Upload upload = findRequiredById(uploadId);
        upload.setApproved(true);
        uploadRepository.save(upload);
        log.info("Upload {} approved", uploadId);
    }

    public void unapproveUpload(UUID uploadId) {
        Upload upload = findRequiredById(uploadId);
        upload.setApproved(false);
        uploadRepository.save(upload);
        log.info("Upload {} unapproved", uploadId);
    }

    public void featureUpload(UUID uploadId) {
        Upload upload = findRequiredById(uploadId);
        upload.setFeatured(true);
        uploadRepository.save(upload);
        log.info("Upload {} featured", uploadId);
    }

    public void unfeatureUpload(UUID uploadId) {
        Upload upload = findRequiredById(uploadId);
        upload.setFeatured(false);
        uploadRepository.save(upload);
        log.info("Upload {} unfeatured", uploadId);
    }

    // ── Deletion ──────────────────────────────────────────────────────────────

    /** Moderator deletion; the acting user is taken from the security context. */
    public void deleteUpload(UUID id) {
        deleteUpload(id, currentUserId().orElse(null));
    }

    /**
     * Deleting an upload that is already deleted is a no-op, so the original deletedAt and
     * deletedBy survive a repeated request.
     */
    void deleteUpload(UUID id, UUID deletedById) {
        Upload upload = uploadRepository.findById(id).orElseThrow(() -> {
            log.warn("Attempted to delete non-existent upload: {}", id);
            return new IllegalArgumentException("Upload not found");
        });
        if (upload.getDeletedAt() != null) {
            log.info("Upload {} was already deleted", id);
            return;
        }
        deleteFromStorage(upload);
        upload.setDeletedAt(Instant.now());
        if (deletedById != null) {
            userService.findById(deletedById).ifPresent(upload::setDeletedBy);
        }
        uploadRepository.save(upload);
    }

    private Optional<UUID> currentUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            return Optional.empty();
        }
        return userService.findByEmail(authentication.getName()).map(User::getId);
    }

    public void deleteUserUpload(UUID uploadId, UUID userId) {
        log.info("User {} deleting upload {}", userId, uploadId);

        Upload upload = uploadRepository.findById(uploadId)
                .orElseThrow(() -> new IllegalArgumentException("Upload not found"));

        if (upload.getUploadedBy() == null || !upload.getUploadedBy().getId().equals(userId)) {
            throw new SecurityException("You can only delete your own uploads");
        }

        deleteFromStorage(upload);
        upload.setDeletedAt(Instant.now());
        userService.findById(userId).ifPresent(upload::setDeletedBy);
        uploadRepository.save(upload);
        log.info("Upload {} deleted by user {}", uploadId, userId);
    }

    private void deleteFromStorage(Upload upload) {
        try {
            String key = r2StorageService.extractObjectKey(upload.getFileUrl());
            if (key != null) r2StorageService.deleteObject(key);
            String thumbKey = upload.getThumbnailUrl();
            if (thumbKey != null && !thumbKey.isBlank()) r2StorageService.deleteObject(thumbKey);
        } catch (Exception e) {
            log.warn("Failed to delete R2 objects for upload {}: {}", upload.getUuid(), e.getMessage());
        }
    }

    // ── Queries ───────────────────────────────────────────────────────────────

    /**
     * One upload for its owner or a moderator. Anyone else, and anyone asking after a deleted
     * upload, gets an empty result: the caller answers 404 so existence is not revealed.
     */
    public Optional<UploadDto> getUploadByIdAsDto(UUID id, UUID requesterId, boolean moderator) {
        Upload upload = uploadRepository.findByUuidAndDeletedAtIsNull(id);
        if (upload == null || !(moderator || isOwner(upload, requesterId))) {
            return Optional.empty();
        }
        return Optional.of(toUploadDto(upload));
    }

    /** Moderators see every upload for the event; everyone else only their own. */
    public Page<UploadDto> getUploadsByEventAsDto(UUID eventId, UUID requesterId, boolean moderator, Pageable pageable) {
        MediaEvent mediaEvent = eventsService.getEventById(eventId)
                .orElseThrow(() -> new IllegalArgumentException("Event not found"));
        if (moderator) {
            return uploadRepository.findByMediaEventAndDeletedAtIsNull(mediaEvent, pageable)
                    .map(this::toUploadDto);
        }
        User requester = userService.findById(requesterId)
                .orElseThrow(() -> new IllegalArgumentException("User not found"));
        return uploadRepository.findByMediaEventAndUploadedByAndDeletedAtIsNull(mediaEvent, requester, pageable)
                .map(this::toUploadDto);
    }

    private static boolean isOwner(Upload upload, UUID userId) {
        return upload.getUploadedBy() != null && upload.getUploadedBy().getId().equals(userId);
    }

    public Page<AdminUploadDto> getAllUploadsForAdmin(Pageable pageable) {
        return uploadRepository.findByDeletedAtIsNull(pageable).map(this::toAdminDto);
    }

    public Page<AdminUploadDto> getUploadsByApprovalStatus(boolean approved, Pageable pageable) {
        return uploadRepository.findByApprovedAndDeletedAtIsNull(approved, pageable).map(this::toAdminDto);
    }

    public Page<AdminUploadDto> getUploadsByFeaturedStatus(boolean featured, Pageable pageable) {
        return uploadRepository.findByFeaturedAndDeletedAtIsNull(featured, pageable).map(this::toAdminDto);
    }

    // ── Stats ─────────────────────────────────────────────────────────────────

    public long countUploadsToday(UUID userId) {
        LocalDate today = LocalDate.now();
        Instant startOfDay = today.atStartOfDay(ZoneId.systemDefault()).toInstant();
        Instant endOfDay = today.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant();
        User user = userService.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("User not found"));
        return uploadRepository.countByUploadedByAndCreatedDateBetweenAndDeletedAtIsNull(user, startOfDay, endOfDay);
    }

    public boolean hasReachedDailyLimit(UUID userId, int dailyLimit) {
        return countUploadsToday(userId) >= dailyLimit;
    }

    public UserStatsResponse getUserStats(UUID userId) {
        User user = userService.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("User not found"));
        long total = uploadRepository.countByUploadedByAndDeletedAtIsNull(user);
        long approved = uploadRepository.countByUploadedByAndApprovedAndDeletedAtIsNull(user, true);
        long featured = uploadRepository.countByUploadedByAndFeaturedAndDeletedAtIsNull(user, true);
        return new UserStatsResponse((int) total, (int) approved, (int) featured, (int) (total - approved));
    }

    // ── Internal helpers ──────────────────────────────────────────────────────

    private Upload findRequiredById(UUID id) {
        return uploadRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Upload not found: " + id));
    }

    /**
     * Only ever built for the upload's owner or a moderator (see the callers), so the uploader
     * id is not hidden for anonymous uploads: neither audience learns anything new from it.
     */
    private UploadDto toUploadDto(Upload upload) {
        return new UploadDto(
                upload.getUuid(),
                upload.getFileName(),
                upload.getFileUrl(),
                upload.getThumbnailUrl(),
                upload.getUploadDescription(),
                upload.getInstagramHandle(),
                upload.getUploadedBy() != null ? upload.getUploadedBy().getId() : null,
                upload.getMediaEvent() != null ? upload.getMediaEvent().getId() : null,
                upload.getMediaEvent() != null ? upload.getMediaEvent().getName() : null,
                upload.getCreatedDate(),
                upload.isApproved(),
                upload.isFeatured(),
                upload.isAnon(),
                upload.getContentType());
    }

    private AdminUploadDto toAdminDto(Upload upload) {
        AdminUploadDto dto = new AdminUploadDto();
        dto.setUuid(upload.getUuid());
        dto.setFileName(upload.getFileName());
        dto.setFileUrl(upload.getFileUrl());
        dto.setUploadDescription(upload.getUploadDescription());
        dto.setInstagramHandle(upload.getInstagramHandle());
        dto.setUploadedBy(upload.getUploadedBy() != null ? upload.getUploadedBy().getId() : null);
        dto.setEventId(upload.getMediaEvent() != null ? upload.getMediaEvent().getId() : null);
        dto.setCreatedDate(upload.getCreatedDate());
        dto.setApproved(upload.isApproved());
        dto.setFeatured(upload.isFeatured());
        dto.setAnon(upload.isAnon());
        dto.setContentType(upload.getContentType());

        try {
            dto.setSecureUrl(r2StorageService.getSecureUrlForStoredFile(
                    upload.getFileUrl(), upload.isApproved(), true));
            dto.setThumbnailUrl(r2StorageService.getSecureThumbnailUrlOrOriginal(
                    upload.getFileUrl(), upload.getThumbnailUrl(), upload.isApproved(), true));
        } catch (Exception e) {
            log.error("Failed to generate secure URLs for upload {}: {}", upload.getUuid(), e.getMessage());
            dto.setSecureUrl(null);
            dto.setThumbnailUrl(null);
        }

        if (upload.getUploadedBy() != null) {
            User u = upload.getUploadedBy();
            dto.setUploaderFirstName(u.getFirstName());
            dto.setUploaderLastName(u.getLastName());
            dto.setUploaderEmail(u.getEmail());
            dto.setUploaderStudentNumber(u.getStudentNumber());
        }

        if (upload.getMediaEvent() != null) {
            dto.setEventName(upload.getMediaEvent().getName());
        }

        return dto;
    }
}
