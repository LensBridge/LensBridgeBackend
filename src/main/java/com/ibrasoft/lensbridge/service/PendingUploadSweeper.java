package com.ibrasoft.lensbridge.service;

import com.ibrasoft.lensbridge.model.upload.PendingUpload;
import com.ibrasoft.lensbridge.repository.upload.PendingUploadRepository;
import com.ibrasoft.lensbridge.repository.upload.UploadRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Deletes the objects of presigned uploads nobody completed, so a client that PUTs a file and
 * never calls {@code complete} does not leave it in the bucket forever.
 * <p>
 * A key is abandoned once it has expired without being claimed, or once a completion took it
 * and has not finished within {@link #STALE_CLAIM}, which only happens when that instance died
 * mid-way. Before deleting, the sweeper checks whether an upload already records the object:
 * that is a completion that crashed between creating the upload and marking the key, and the
 * object is kept.
 * <p>
 * An expired key can no longer be claimed, so nothing races the sweeper for it. If the object
 * cannot be deleted the row stays and the next run tries again.
 */
@Component
@Slf4j
public class PendingUploadSweeper {

    /** Far beyond how long hashing even the largest allowed object takes. */
    static final Duration STALE_CLAIM = Duration.ofHours(1);
    /** Completed and rejected rows are kept this long, for anyone looking into an upload. */
    static final Duration FINISHED_RETENTION = Duration.ofDays(7);
    static final int BATCH = 200;

    private final PendingUploadRepository pendingUploads;
    private final UploadRepository uploads;
    private final PrivateMediaStorage storage;
    private final Clock clock;

    @Autowired
    public PendingUploadSweeper(PendingUploadRepository pendingUploads, UploadRepository uploads,
                                PrivateMediaStorage storage) {
        this(pendingUploads, uploads, storage, Clock.systemUTC());
    }

    PendingUploadSweeper(PendingUploadRepository pendingUploads, UploadRepository uploads,
                         PrivateMediaStorage storage, Clock clock) {
        this.pendingUploads = pendingUploads;
        this.uploads = uploads;
        this.storage = storage;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "PT10M", initialDelayString = "PT2M")
    public void sweep() {
        Instant now = clock.instant();
        int deleted = 0;
        List<PendingUpload> abandoned = pendingUploads.findAbandoned(
                now, now.minus(STALE_CLAIM), PageRequest.of(0, BATCH));
        for (PendingUpload pending : abandoned) {
            if (sweep(pending)) deleted++;
        }
        int purged = pendingUploads.deleteFinishedBefore(now.minus(FINISHED_RETENTION));
        if (deleted > 0 || purged > 0) {
            log.info("Pending uploads: deleted {} abandoned object(s), forgot {} finished row(s)", deleted, purged);
        }
    }

    /** @return whether an abandoned object was deleted */
    boolean sweep(PendingUpload pending) {
        String key = pending.getObjectKey();
        try {
            if (uploads.existsByFileUrl(key)) {
                pendingUploads.markCompleted(pending.getId(), null);
                log.info("Pending upload {} was recorded as an upload after all; keeping {}", pending.getId(), key);
                return false;
            }
            storage.deleteObject(key);
            pendingUploads.deleteIfStatus(pending.getId(), pending.getStatus());
            return true;
        } catch (RuntimeException e) {
            log.warn("Could not sweep abandoned upload {} ({}); will retry: {}", pending.getId(), key, e.getMessage());
            return false;
        }
    }
}
