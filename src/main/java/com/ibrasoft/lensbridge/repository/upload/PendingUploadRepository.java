package com.ibrasoft.lensbridge.repository.upload;

import com.ibrasoft.lensbridge.model.upload.PendingUpload;
import com.ibrasoft.lensbridge.model.upload.PendingUploadStatus;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Each state change is a conditional update whose row count is the answer: 1 when this caller
 * made the change, 0 when the row was not in the state the change starts from (someone else got
 * there first, or it expired). The persistence context is cleared afterwards so an already
 * loaded copy cannot be flushed back over the update.
 */
@Repository
public interface PendingUploadRepository extends JpaRepository<PendingUpload, UUID> {

    Optional<PendingUpload> findByObjectKey(String objectKey);

    /**
     * Takes an issued, unexpired key for a completion request. Only one request can hold a key
     * at a time, on any instance.
     */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update PendingUpload p set p.status = :completing, p.claimedAt = :now "
            + "where p.id = :id and p.userId = :userId and p.status = :issued and p.expiresAt > :now")
    int claim(@Param("id") UUID id, @Param("userId") UUID userId, @Param("now") Instant now,
              @Param("issued") PendingUploadStatus issued,
              @Param("completing") PendingUploadStatus completing);

    default int claim(UUID id, UUID userId, Instant now) {
        return claim(id, userId, now, PendingUploadStatus.ISSUED, PendingUploadStatus.COMPLETING);
    }

    /** Moves a held key on to {@code to}: back to ISSUED for a retry, or to REJECTED. */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update PendingUpload p set p.status = :to "
            + "where p.id = :id and p.status = :completing")
    int finish(@Param("id") UUID id, @Param("to") PendingUploadStatus to,
               @Param("completing") PendingUploadStatus completing);

    default int release(UUID id) {
        return finish(id, PendingUploadStatus.ISSUED, PendingUploadStatus.COMPLETING);
    }

    default int markRejected(UUID id) {
        return finish(id, PendingUploadStatus.REJECTED, PendingUploadStatus.COMPLETING);
    }

    /** Records the upload a key became. From COMPLETING, or from any state for the sweeper. */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update PendingUpload p set p.status = :completed, p.uploadId = :uploadId "
            + "where p.id = :id and p.status <> :completed")
    int markCompleted(@Param("id") UUID id, @Param("uploadId") UUID uploadId,
                      @Param("completed") PendingUploadStatus completed);

    default int markCompleted(UUID id, UUID uploadId) {
        return markCompleted(id, uploadId, PendingUploadStatus.COMPLETED);
    }

    /**
     * Keys nobody completed: issued and expired, or held by a completion request that started
     * before {@code claimedBefore} and never finished (its instance died mid-way).
     */
    @Query("select p from PendingUpload p "
            + "where (p.status = :issued and p.expiresAt < :now) "
            + "or (p.status = :completing and p.claimedAt < :claimedBefore) "
            + "order by p.createdAt")
    List<PendingUpload> findAbandoned(@Param("now") Instant now,
                                      @Param("claimedBefore") Instant claimedBefore,
                                      @Param("issued") PendingUploadStatus issued,
                                      @Param("completing") PendingUploadStatus completing,
                                      Pageable page);

    default List<PendingUpload> findAbandoned(Instant now, Instant claimedBefore, Pageable page) {
        return findAbandoned(now, claimedBefore, PendingUploadStatus.ISSUED, PendingUploadStatus.COMPLETING, page);
    }

    /** Removes an abandoned row, but only if it is still in the state it was found in. */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("delete from PendingUpload p where p.id = :id and p.status = :status")
    int deleteIfStatus(@Param("id") UUID id, @Param("status") PendingUploadStatus status);

    /** Forgets finished rows once they are old enough to be of no more use. */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("delete from PendingUpload p where p.status in :finished and p.createdAt < :before")
    int deleteFinishedBefore(@Param("before") Instant before,
                             @Param("finished") List<PendingUploadStatus> finished);

    default int deleteFinishedBefore(Instant before) {
        return deleteFinishedBefore(before, List.of(PendingUploadStatus.COMPLETED, PendingUploadStatus.REJECTED));
    }
}
