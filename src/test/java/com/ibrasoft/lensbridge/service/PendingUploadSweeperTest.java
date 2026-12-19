package com.ibrasoft.lensbridge.service;

import com.ibrasoft.lensbridge.model.upload.PendingUpload;
import com.ibrasoft.lensbridge.model.upload.PendingUploadStatus;
import com.ibrasoft.lensbridge.repository.upload.PendingUploadRepository;
import com.ibrasoft.lensbridge.repository.upload.UploadRepository;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PendingUploadSweeperTest {

    private static final Instant NOW = Instant.parse("2026-12-19T12:00:00Z");

    private final PendingUploadRepository repo = mock(PendingUploadRepository.class);
    private final PendingUploadDbFake db = PendingUploadDbFake.backing(repo);
    private final UploadRepository uploads = mock(UploadRepository.class);
    private final PrivateMediaStorage storage = mock(PrivateMediaStorage.class);
    private final PendingUploadDbFake.MutableClock clock = new PendingUploadDbFake.MutableClock(NOW);
    private final PendingUploadSweeper sweeper = new PendingUploadSweeper(repo, uploads, storage, clock);

    private PendingUpload row(PendingUploadStatus status, Instant createdAt, Instant expiresAt, Instant claimedAt) {
        UUID id = UUID.randomUUID();
        PendingUpload row = PendingUpload.builder()
                .id(id)
                .objectKey("images/" + id)
                .userId(UUID.randomUUID())
                .eventId(UUID.randomUUID())
                .status(status)
                .createdAt(createdAt)
                .expiresAt(expiresAt)
                .claimedAt(claimedAt)
                .build();
        db.insert(row);
        return row;
    }

    private PendingUpload issued(Instant expiresAt) {
        return row(PendingUploadStatus.ISSUED, expiresAt.minus(Duration.ofMinutes(20)), expiresAt, null);
    }

    @Test
    void anExpiredKeyHasItsObjectDeletedAndIsForgotten() {
        PendingUpload expired = issued(NOW.minusSeconds(1));

        sweeper.sweep();

        verify(storage).deleteObject(expired.getObjectKey());
        assertThat(db.row(expired.getId())).isNull();
    }

    @Test
    void aKeyStillInItsWindowIsLeftAlone() {
        PendingUpload live = issued(NOW.plusSeconds(60));

        sweeper.sweep();

        verify(storage, never()).deleteObject(anyString());
        assertThat(db.row(live.getId()).getStatus()).isEqualTo(PendingUploadStatus.ISSUED);
    }

    @Test
    void aCompletionThatDiedMidWayIsSweptOnceItsClaimIsStale() {
        PendingUpload stale = row(PendingUploadStatus.COMPLETING, NOW.minus(Duration.ofHours(2)),
                NOW.minus(Duration.ofMinutes(100)), NOW.minus(PendingUploadSweeper.STALE_CLAIM).minusSeconds(1));
        PendingUpload running = row(PendingUploadStatus.COMPLETING, NOW.minus(Duration.ofMinutes(30)),
                NOW.minus(Duration.ofMinutes(10)), NOW.minus(Duration.ofMinutes(12)));

        sweeper.sweep();

        verify(storage).deleteObject(stale.getObjectKey());
        verify(storage, never()).deleteObject(running.getObjectKey());
        assertThat(db.row(stale.getId())).isNull();
        assertThat(db.row(running.getId()).getStatus()).isEqualTo(PendingUploadStatus.COMPLETING);
    }

    /** A completion that created the upload and then crashed before marking its key. */
    @Test
    void anObjectAnUploadRecordsIsKeptAndItsKeyMarkedCompleted() {
        PendingUpload recorded = issued(NOW.minusSeconds(1));
        when(uploads.existsByFileUrl(recorded.getObjectKey())).thenReturn(true);

        sweeper.sweep();

        verify(storage, never()).deleteObject(anyString());
        assertThat(db.row(recorded.getId()).getStatus()).isEqualTo(PendingUploadStatus.COMPLETED);
    }

    @Test
    void aKeyWhoseObjectCannotBeDeletedIsKeptForTheNextRun() {
        PendingUpload expired = issued(NOW.minusSeconds(1));
        doThrow(new RuntimeException("R2 down")).when(storage).deleteObject(expired.getObjectKey());

        sweeper.sweep();

        assertThat(db.row(expired.getId()).getStatus()).isEqualTo(PendingUploadStatus.ISSUED);
    }

    @Test
    void finishedKeysAreForgottenAfterTheRetentionAndNotBefore() {
        Instant old = NOW.minus(PendingUploadSweeper.FINISHED_RETENTION).minusSeconds(1);
        Instant recent = NOW.minus(Duration.ofDays(1));
        PendingUpload oldCompleted = row(PendingUploadStatus.COMPLETED, old, old.plusSeconds(60), old);
        PendingUpload oldRejected = row(PendingUploadStatus.REJECTED, old, old.plusSeconds(60), old);
        PendingUpload recentCompleted = row(PendingUploadStatus.COMPLETED, recent, recent.plusSeconds(60), recent);

        sweeper.sweep();

        assertThat(db.row(oldCompleted.getId())).isNull();
        assertThat(db.row(oldRejected.getId())).isNull();
        assertThat(db.row(recentCompleted.getId())).isNotNull();
        // finished keys never cost their object: it is an upload's, or already gone
        verify(storage, never()).deleteObject(anyString());
    }
}
