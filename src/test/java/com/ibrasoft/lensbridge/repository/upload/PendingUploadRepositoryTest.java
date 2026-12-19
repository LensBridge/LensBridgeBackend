package com.ibrasoft.lensbridge.repository.upload;

import com.ibrasoft.lensbridge.model.upload.PendingUpload;
import com.ibrasoft.lensbridge.model.upload.PendingUploadStatus;
import com.ibrasoft.lensbridge.repository.sql.SqliteDataJpaTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The conditional updates the upload workflow and the sweeper rely on, on a real database. */
@SqliteDataJpaTest
class PendingUploadRepositoryTest {

    // SQLite keeps milliseconds; a whole-second clock keeps comparisons exact.
    private static final Instant NOW = Instant.now().truncatedTo(ChronoUnit.SECONDS);

    @Autowired
    private PendingUploadRepository repository;

    private PendingUpload save(UUID userId, PendingUploadStatus status, Instant expiresAt, Instant claimedAt) {
        UUID id = UUID.randomUUID();
        return repository.saveAndFlush(PendingUpload.builder()
                .id(id)
                .objectKey("images/" + id)
                .userId(userId)
                .eventId(UUID.randomUUID())
                .status(status)
                .createdAt(expiresAt.minus(Duration.ofMinutes(20)))
                .expiresAt(expiresAt)
                .claimedAt(claimedAt)
                .build());
    }

    private PendingUploadStatus statusOf(PendingUpload p) {
        return repository.findById(p.getId()).orElseThrow().getStatus();
    }

    @Test
    void aKeyIsFoundByItsObjectKey() {
        PendingUpload p = save(UUID.randomUUID(), PendingUploadStatus.ISSUED, NOW.plusSeconds(60), null);

        assertThat(repository.findByObjectKey(p.getObjectKey())).map(PendingUpload::getId).contains(p.getId());
        assertThat(repository.findByObjectKey("images/" + UUID.randomUUID())).isEmpty();
    }

    @Test
    void onlyOneClaimWins() {
        UUID user = UUID.randomUUID();
        PendingUpload p = save(user, PendingUploadStatus.ISSUED, NOW.plusSeconds(60), null);

        assertThat(repository.claim(p.getId(), user, NOW)).isEqualTo(1);
        assertThat(repository.claim(p.getId(), user, NOW)).isZero();

        PendingUpload reloaded = repository.findById(p.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(PendingUploadStatus.COMPLETING);
        assertThat(reloaded.getClaimedAt()).isEqualTo(NOW);
    }

    @Test
    void aClaimNeedsTheRightUserAndAnUnexpiredKey() {
        UUID user = UUID.randomUUID();
        PendingUpload live = save(user, PendingUploadStatus.ISSUED, NOW.plusSeconds(60), null);
        PendingUpload expired = save(user, PendingUploadStatus.ISSUED, NOW.minusSeconds(1), null);

        assertThat(repository.claim(live.getId(), UUID.randomUUID(), NOW)).isZero();
        assertThat(repository.claim(expired.getId(), user, NOW)).isZero();

        assertThat(statusOf(live)).isEqualTo(PendingUploadStatus.ISSUED);
        assertThat(statusOf(expired)).isEqualTo(PendingUploadStatus.ISSUED);
    }

    @Test
    void releaseAndRejectOnlyMoveAHeldKey() {
        UUID user = UUID.randomUUID();
        PendingUpload p = save(user, PendingUploadStatus.ISSUED, NOW.plusSeconds(60), null);

        assertThat(repository.release(p.getId())).isZero();
        assertThat(repository.markRejected(p.getId())).isZero();

        repository.claim(p.getId(), user, NOW);
        assertThat(repository.release(p.getId())).isEqualTo(1);
        assertThat(statusOf(p)).isEqualTo(PendingUploadStatus.ISSUED);

        repository.claim(p.getId(), user, NOW);
        assertThat(repository.markRejected(p.getId())).isEqualTo(1);
        assertThat(statusOf(p)).isEqualTo(PendingUploadStatus.REJECTED);

        // a settled key is not handed back
        assertThat(repository.release(p.getId())).isZero();
        assertThat(statusOf(p)).isEqualTo(PendingUploadStatus.REJECTED);
    }

    @Test
    void markCompletedRecordsTheUploadOnce() {
        UUID user = UUID.randomUUID();
        PendingUpload p = save(user, PendingUploadStatus.ISSUED, NOW.plusSeconds(60), null);
        repository.claim(p.getId(), user, NOW);
        UUID uploadId = UUID.randomUUID();

        assertThat(repository.markCompleted(p.getId(), uploadId)).isEqualTo(1);
        assertThat(repository.markCompleted(p.getId(), UUID.randomUUID())).isZero();

        PendingUpload reloaded = repository.findById(p.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(PendingUploadStatus.COMPLETED);
        assertThat(reloaded.getUploadId()).isEqualTo(uploadId);
    }

    @Test
    void abandonedKeysAreExpiredIssuedOnesAndStaleClaims() {
        UUID user = UUID.randomUUID();
        PendingUpload expired = save(user, PendingUploadStatus.ISSUED, NOW.minusSeconds(1), null);
        PendingUpload live = save(user, PendingUploadStatus.ISSUED, NOW.plusSeconds(60), null);
        PendingUpload staleClaim = save(user, PendingUploadStatus.COMPLETING, NOW.minus(Duration.ofHours(2)),
                NOW.minus(Duration.ofHours(2)));
        PendingUpload freshClaim = save(user, PendingUploadStatus.COMPLETING, NOW.minusSeconds(1), NOW.minusSeconds(30));
        PendingUpload completed = save(user, PendingUploadStatus.COMPLETED, NOW.minus(Duration.ofHours(2)), null);

        assertThat(repository.findAbandoned(NOW, NOW.minus(Duration.ofHours(1)), PageRequest.of(0, 50)))
                .extracting(PendingUpload::getId)
                .containsExactlyInAnyOrder(expired.getId(), staleClaim.getId())
                .doesNotContain(live.getId(), freshClaim.getId(), completed.getId());
    }

    @Test
    void deleteIfStatusLeavesARowThatMovedOn() {
        UUID user = UUID.randomUUID();
        PendingUpload p = save(user, PendingUploadStatus.ISSUED, NOW.plusSeconds(60), null);
        repository.claim(p.getId(), user, NOW);

        assertThat(repository.deleteIfStatus(p.getId(), PendingUploadStatus.ISSUED)).isZero();
        assertThat(repository.deleteIfStatus(p.getId(), PendingUploadStatus.COMPLETING)).isEqualTo(1);
        assertThat(repository.findById(p.getId())).isEmpty();
    }

    @Test
    void onlyOldFinishedRowsArePurged() {
        UUID user = UUID.randomUUID();
        Instant old = NOW.minus(Duration.ofDays(8));
        PendingUpload oldCompleted = save(user, PendingUploadStatus.COMPLETED, old, null);
        PendingUpload oldRejected = save(user, PendingUploadStatus.REJECTED, old, null);
        PendingUpload oldIssued = save(user, PendingUploadStatus.ISSUED, old, null);
        PendingUpload recentCompleted = save(user, PendingUploadStatus.COMPLETED, NOW, null);

        assertThat(repository.deleteFinishedBefore(NOW.minus(Duration.ofDays(7)))).isEqualTo(2);

        assertThat(repository.findById(oldCompleted.getId())).isEmpty();
        assertThat(repository.findById(oldRejected.getId())).isEmpty();
        // an unfinished key is the sweeper's, since its object may still need deleting
        assertThat(repository.findById(oldIssued.getId())).isPresent();
        assertThat(repository.findById(recentCompleted.getId())).isPresent();
    }
}
