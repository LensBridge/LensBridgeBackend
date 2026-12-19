package com.ibrasoft.lensbridge.service;

import com.ibrasoft.lensbridge.dto.upload.response.ErrorResponse;
import com.ibrasoft.lensbridge.dto.upload.response.PresignedUploadResponse;
import com.ibrasoft.lensbridge.dto.upload.response.UploadCompletionResponse;
import com.ibrasoft.lensbridge.exception.ApiResponseException;
import com.ibrasoft.lensbridge.exception.EventNotAcceptingUploadsException;
import com.ibrasoft.lensbridge.model.auth.Role;
import com.ibrasoft.lensbridge.model.upload.PendingUpload;
import com.ibrasoft.lensbridge.model.upload.PendingUploadStatus;
import com.ibrasoft.lensbridge.model.upload.Upload;
import com.ibrasoft.lensbridge.repository.upload.PendingUploadRepository;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Two-step direct-to-R2 upload: {@link #initiateUpload} hands out a presigned PUT URL for a
 * fresh object key, the client uploads, then {@link #completeUpload} verifies the object and
 * records it.
 * <p>
 * The object key in the second step comes from the client, so it is never trusted on its own:
 * it must be one this user was issued, for this event, and only such a key may ever be verified,
 * recorded or deleted. Issued keys are {@link PendingUpload} rows, so they survive a restart and
 * every instance sees the same ones. A completion takes its key with a conditional update, so
 * two requests (on any instance) can never both record one object. Keys nobody completes are
 * cleaned up, objects included, by {@link PendingUploadSweeper}.
 */
@Service
@Slf4j
public class UploadWorkflowService {

    /** Exactly what {@link #initiateUpload} issues, so a client cannot name any other object. */
    private static final Pattern ISSUED_KEY = Pattern.compile(
            "images/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    /** Kept past the URL's expiry because a PUT can start just before it and finish after. */
    static final Duration ISSUED_KEY_GRACE = Duration.ofMinutes(5);

    private final UploadService uploadService;
    private final PrivateMediaStorage r2StorageService;
    private final UploadLimitsService uploadLimitsService;
    private final EventsService eventsService;
    private final ImageProcessingService imageProcessingService;
    private final PendingUploadRepository pendingUploads;
    private final Clock clock;

    @Autowired
    public UploadWorkflowService(UploadService uploadService,
                                 PrivateMediaStorage r2StorageService,
                                 UploadLimitsService uploadLimitsService,
                                 EventsService eventsService,
                                 ImageProcessingService imageProcessingService,
                                 PendingUploadRepository pendingUploads) {
        this(uploadService, r2StorageService, uploadLimitsService, eventsService,
                imageProcessingService, pendingUploads, Clock.systemUTC());
    }

    UploadWorkflowService(UploadService uploadService,
                          PrivateMediaStorage r2StorageService,
                          UploadLimitsService uploadLimitsService,
                          EventsService eventsService,
                          ImageProcessingService imageProcessingService,
                          PendingUploadRepository pendingUploads,
                          Clock clock) {
        this.uploadService = uploadService;
        this.r2StorageService = r2StorageService;
        this.uploadLimitsService = uploadLimitsService;
        this.eventsService = eventsService;
        this.imageProcessingService = imageProcessingService;
        this.pendingUploads = pendingUploads;
        this.clock = clock;
    }

    public PresignedUploadResponse initiateUpload(
            UUID eventId,
            String filename,
            String contentType,
            long fileSize,
            String expectedSha256,
            UUID userId,
            Role role) {

        if (!eventsService.isEventAcceptingUploads(eventId)) {
            throw new EventNotAcceptingUploadsException(eventId);
        }

        uploadLimitsService.validateUpload(userId, role, fileSize, contentType);

        UUID pendingId = UUID.randomUUID();
        String objectKey = "images/" + pendingId;
        String presignedUrl = r2StorageService.generatePresignedUploadUrl(objectKey, contentType, fileSize);
        Instant now = clock.instant();
        pendingUploads.save(PendingUpload.builder()
                .id(pendingId)
                .objectKey(objectKey)
                .userId(userId)
                .eventId(eventId)
                .status(PendingUploadStatus.ISSUED)
                .createdAt(now)
                .expiresAt(now.plus(Duration.ofMinutes(r2StorageService.getUrlExpirationMinutes()))
                        .plus(ISSUED_KEY_GRACE))
                .build());

        PresignedUploadResponse.PresignedUploadResponseBuilder builder = PresignedUploadResponse.builder()
                .uploadUrl(presignedUrl)
                .objectKey(objectKey)
                .eventId(eventId)
                .method("PUT")
                .contentType(contentType)
                .expiresInMinutes((int) r2StorageService.getUrlExpirationMinutes())
                .expectedSha256(expectedSha256);

        log.info("Presigned upload initiated for event {}, role {}, file: {}, size: {}MB",
                eventId, role, filename, fileSize / 1024 / 1024);

        return builder.build();
    }

    /**
     * @param contentType the client's claim, unused: the limits are checked against the content
     *                    type and size R2 reports for the stored object
     */
    public UploadCompletionResponse completeUpload(
            UUID eventId,
            String objectKey,
            String filename,
            String contentType,
            long fileSize,
            String instagramHandle,
            String description,
            boolean anon,
            String expectedSha256,
            UUID userId,
            Role role) {

        PendingUpload pending = claim(objectKey, eventId, userId);
        try {
            if (uploadService.isObjectKeyInUse(objectKey)) {
                pendingUploads.markRejected(pending.getId());
                throw badRequest("This file has already been submitted");
            }

            if (!r2StorageService.objectExists(objectKey)) {
                throw badRequest("File not found in storage: " + objectKey);
            }

            verifyStoredObject(pending, eventId, objectKey, fileSize, expectedSha256, userId, role);

            Upload upload = uploadService.createUpload(
                    objectKey, filename, eventId, description, instagramHandle, anon, userId);
            pendingUploads.markCompleted(pending.getId(), upload.getUuid());

            imageProcessingService.generateThumbnail(upload);

            log.info("Upload completed for event {}: {}", eventId, upload.getUuid());

            return UploadCompletionResponse.builder()
                    .uploadId(upload.getUuid())
                    .objectKey(objectKey)
                    .eventId(eventId)
                    .verified(true)
                    .fileSize(fileSize)
                    .build();
        } finally {
            // Hands the key back if nothing settled it: the object was not there yet, could not
            // be read, or the database failed. Once completed or rejected the key is no longer
            // COMPLETING, so this changes nothing.
            try {
                pendingUploads.release(pending.getId());
            } catch (RuntimeException e) {
                // Never mask the outcome; an unreleased key is swept once its claim goes stale.
                log.warn("Could not release upload key {}: {}", objectKey, e.getMessage());
            }
        }
    }

    /**
     * Takes the key for this completion, before R2 is touched. It must be one this user was
     * issued, for this event, still unexpired, and not held or finished by another request.
     * This is what stops a client naming someone else's object (or a poster, or a thumbnail)
     * and having it claimed as their own upload or deleted by a failed integrity check.
     */
    private PendingUpload claim(String objectKey, UUID eventId, UUID userId) {
        if (objectKey == null || !ISSUED_KEY.matcher(objectKey).matches()) {
            throw unknownKey();
        }
        Optional<PendingUpload> found = pendingUploads.findByObjectKey(objectKey);
        if (found.isEmpty() || !userId.equals(found.get().getUserId())) {
            throw unknownKey();
        }
        PendingUpload pending = found.get();
        if (!eventId.equals(pending.getEventId())) {
            throw badRequest("This upload was started for a different event");
        }
        if (pendingUploads.claim(pending.getId(), userId, clock.instant()) == 1) {
            return pending;
        }
        PendingUploadStatus status = pendingUploads.findById(pending.getId())
                .map(PendingUpload::getStatus)
                .orElse(null);
        if (status == PendingUploadStatus.COMPLETING) {
            throw badRequest("This upload is already being completed");
        }
        if (status == PendingUploadStatus.COMPLETED) {
            throw badRequest("This file has already been submitted");
        }
        throw unknownKey();
    }

    /**
     * Checks what R2 actually holds against the rules, not against the client's description of it.
     * A rejection (closed event, a limit, a size or hash mismatch) deletes the object: the key is
     * one this user was issued, so the file would otherwise sit in the bucket unreferenced. A
     * failure to read the object at all is not a verdict on it, so it is left for a retry.
     */
    private void verifyStoredObject(PendingUpload pending, UUID eventId, String objectKey,
            long expectedSize, String expectedSha256, UUID userId, Role role) {
        R2StorageService.R2ObjectMetadata stored;
        try {
            stored = r2StorageService.getObjectMetadata(objectKey);
        } catch (Exception e) {
            throw unverifiable(objectKey, e);
        }

        if (!eventsService.isEventAcceptingUploads(eventId)) {
            throw rejected(pending, objectKey, new EventNotAcceptingUploadsException(eventId));
        }

        if (stored.contentLength() != expectedSize) {
            throw rejected(pending, objectKey, new ApiResponseException(
                    HttpStatus.BAD_REQUEST,
                    ErrorResponse.of("File size mismatch: expected " + expectedSize
                            + " bytes, got " + stored.contentLength()),
                    "File size mismatch"));
        }

        try {
            uploadLimitsService.validateUpload(userId, role, stored.contentLength(), stored.contentType());
        } catch (RuntimeException e) {
            throw rejected(pending, objectKey, e);
        }

        String actualHash;
        try {
            actualHash = r2StorageService.calculateSha256Hash(objectKey);
        } catch (Exception e) {
            throw unverifiable(objectKey, e);
        }
        if (!actualHash.equalsIgnoreCase(expectedSha256)) {
            throw rejected(pending, objectKey, new ApiResponseException(
                    HttpStatus.BAD_REQUEST,
                    ErrorResponse.of("File integrity check failed"),
                    "SHA-256 mismatch"));
        }
    }

    /**
     * The object breaks a rule: the key is closed for good and the object deleted. If the delete
     * fails the object stays behind, but the key can never be completed again.
     */
    private RuntimeException rejected(PendingUpload pending, String objectKey, RuntimeException cause) {
        pendingUploads.markRejected(pending.getId());
        try {
            r2StorageService.deleteObject(objectKey);
        } catch (Exception e) {
            log.warn("Could not delete rejected object {}: {}", objectKey, e.getMessage());
        }
        return cause;
    }

    private ApiResponseException unverifiable(String objectKey, Exception cause) {
        log.warn("Integrity verification failed for {}: {}", objectKey, cause.getMessage());
        return badRequest("Failed to verify file integrity");
    }

    private static ApiResponseException unknownKey() {
        return badRequest("Unknown or expired upload; start the upload again");
    }

    private static ApiResponseException badRequest(String message) {
        return new ApiResponseException(HttpStatus.BAD_REQUEST, ErrorResponse.of(message), message);
    }
}
