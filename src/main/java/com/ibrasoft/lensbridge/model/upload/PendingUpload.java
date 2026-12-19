package com.ibrasoft.lensbridge.model.upload;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

/**
 * An object key handed out with a presigned PUT, from presign until it is completed, rejected
 * or abandoned.
 * <p>
 * The completion request names the key it uploaded to, so this row is what proves the key was
 * issued to that user for that event; nothing else may be verified, recorded or deleted. Kept in
 * the database rather than in memory, a restart between the two steps no longer loses it, two
 * instances agree on it, and a key whose upload was never completed can be found and its object
 * deleted ({@code PendingUploadSweeper}).
 */
@Entity
@Table(name = "pending_uploads", indexes = {
        @Index(name = "idx_pending_uploads_object_key", columnList = "object_key", unique = true),
        @Index(name = "idx_pending_uploads_status_expires", columnList = "status, expires_at")
})
@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
public class PendingUpload {

    /** Assigned at presign, and part of the object key. */
    @Id
    private UUID id;

    @Column(name = "object_key", nullable = false)
    private String objectKey;

    /** Who may complete it. */
    @Column(name = "user_id", nullable = false)
    private UUID userId;

    /** The event it was presigned for; it can only be completed for that event. */
    @Column(name = "event_id", nullable = false)
    private UUID eventId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private PendingUploadStatus status;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    /** After this it can no longer be completed, and its object is swept. */
    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    /** When the current (or last) completion request took it. */
    @Column(name = "claimed_at")
    private Instant claimedAt;

    /** The upload it became, once completed. */
    @Column(name = "upload_id")
    private UUID uploadId;
}
