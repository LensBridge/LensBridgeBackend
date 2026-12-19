package com.ibrasoft.lensbridge.service;

import com.ibrasoft.lensbridge.model.upload.PendingUpload;
import com.ibrasoft.lensbridge.model.upload.PendingUploadStatus;
import com.ibrasoft.lensbridge.repository.upload.PendingUploadRepository;
import org.springframework.data.domain.Pageable;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;

/**
 * Backs a mocked {@link PendingUploadRepository} with an in-memory "table", so the services can
 * be tested against the conditional-update semantics without a database. Reads hand out copies,
 * like a fresh persistence context would. The rules mirror the JPQL in the repository;
 * {@code PendingUploadRepositoryTest} runs that JPQL against SQLite.
 */
final class PendingUploadDbFake {

    private final Map<UUID, PendingUpload> table = new HashMap<>();

    static PendingUploadDbFake backing(PendingUploadRepository repo) {
        PendingUploadDbFake db = new PendingUploadDbFake();
        db.install(repo);
        return db;
    }

    /** The row as the "database" holds it, or null. */
    PendingUpload row(UUID id) {
        return table.get(id);
    }

    PendingUpload rowFor(String objectKey) {
        return table.values().stream().filter(p -> p.getObjectKey().equals(objectKey)).findFirst().orElse(null);
    }

    java.util.Collection<PendingUpload> rows() {
        return table.values();
    }

    void insert(PendingUpload row) {
        table.put(row.getId(), copy(row));
    }

    private static PendingUpload copy(PendingUpload p) {
        return p.toBuilder().build();
    }

    private void install(PendingUploadRepository repo) {
        lenient().when(repo.save(any(PendingUpload.class))).thenAnswer(inv -> {
            PendingUpload p = inv.getArgument(0);
            table.put(p.getId(), copy(p));
            return p;
        });
        lenient().when(repo.findByObjectKey(any())).thenAnswer(inv ->
                Optional.ofNullable(rowFor(inv.getArgument(0))).map(PendingUploadDbFake::copy));
        lenient().when(repo.findById(any())).thenAnswer(inv ->
                Optional.ofNullable(table.get(inv.<UUID>getArgument(0))).map(PendingUploadDbFake::copy));
        lenient().when(repo.claim(any(), any(), any(Instant.class))).thenAnswer(inv -> {
            PendingUpload p = table.get(inv.<UUID>getArgument(0));
            Instant now = inv.getArgument(2);
            if (p == null || !p.getUserId().equals(inv.getArgument(1))
                    || p.getStatus() != PendingUploadStatus.ISSUED || !p.getExpiresAt().isAfter(now)) {
                return 0;
            }
            p.setStatus(PendingUploadStatus.COMPLETING);
            p.setClaimedAt(now);
            return 1;
        });
        lenient().when(repo.release(any())).thenAnswer(inv ->
                move(inv.getArgument(0), PendingUploadStatus.ISSUED));
        lenient().when(repo.markRejected(any())).thenAnswer(inv ->
                move(inv.getArgument(0), PendingUploadStatus.REJECTED));
        lenient().when(repo.markCompleted(any(), any())).thenAnswer(inv -> {
            PendingUpload p = table.get(inv.<UUID>getArgument(0));
            if (p == null || p.getStatus() == PendingUploadStatus.COMPLETED) return 0;
            p.setStatus(PendingUploadStatus.COMPLETED);
            p.setUploadId(inv.getArgument(1));
            return 1;
        });
        lenient().when(repo.findAbandoned(any(Instant.class), any(Instant.class), any(Pageable.class))).thenAnswer(inv -> {
            Instant now = inv.getArgument(0);
            Instant claimedBefore = inv.getArgument(1);
            Pageable page = inv.getArgument(2);
            List<PendingUpload> found = table.values().stream()
                    .filter(p -> (p.getStatus() == PendingUploadStatus.ISSUED && p.getExpiresAt().isBefore(now))
                            || (p.getStatus() == PendingUploadStatus.COMPLETING && p.getClaimedAt().isBefore(claimedBefore)))
                    .sorted(Comparator.comparing(PendingUpload::getCreatedAt))
                    .limit(page.getPageSize())
                    .map(PendingUploadDbFake::copy)
                    .toList();
            return found;
        });
        lenient().when(repo.deleteIfStatus(any(), any())).thenAnswer(inv -> {
            PendingUpload p = table.get(inv.<UUID>getArgument(0));
            if (p == null || p.getStatus() != inv.getArgument(1)) return 0;
            table.remove(p.getId());
            return 1;
        });
        lenient().when(repo.deleteFinishedBefore(any(Instant.class))).thenAnswer(inv -> {
            Instant before = inv.getArgument(0);
            List<UUID> gone = table.values().stream()
                    .filter(p -> (p.getStatus() == PendingUploadStatus.COMPLETED
                            || p.getStatus() == PendingUploadStatus.REJECTED) && p.getCreatedAt().isBefore(before))
                    .map(PendingUpload::getId)
                    .toList();
            gone.forEach(table::remove);
            return gone.size();
        });
    }

    /** COMPLETING to {@code to}, as {@code PendingUploadRepository#finish}. */
    private int move(UUID id, PendingUploadStatus to) {
        PendingUpload p = table.get(id);
        if (p == null || p.getStatus() != PendingUploadStatus.COMPLETING) return 0;
        p.setStatus(to);
        return 1;
    }

    /** A clock a test can move forward. */
    static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant start) {
            this.now = start;
        }

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
