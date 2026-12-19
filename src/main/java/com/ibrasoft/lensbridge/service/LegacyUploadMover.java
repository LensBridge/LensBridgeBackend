package com.ibrasoft.lensbridge.service;

import com.ibrasoft.lensbridge.config.ImageProcessingProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CopyObjectRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;

/**
 * Moves media submissions stored before the bucket split (originals under {@code images/} and
 * thumbnails under the thumbnail folder) from the public bucket to the private one, keeping
 * their keys, so every existing upload row still points at its file.
 * <p>
 * Off unless {@code lensbridge.storage.move-legacy-uploads=true}
 * ({@code LENSBRIDGE_STORAGE_MOVE_LEGACY_UPLOADS}). Turn it on together with
 * {@code cloudflare.r2.private-bucket-name}: until it has run, existing uploads are looked for in
 * the private bucket and not found. It runs once per start and is safe to leave on: each object
 * is copied, checked by size in its new place, and only then deleted from the old one, and an
 * object already in the private bucket is not copied again. Posters are stored outside these
 * prefixes and never touched.
 */
@Component
@ConditionalOnProperty(name = "lensbridge.storage.move-legacy-uploads", havingValue = "true")
@Slf4j
public class LegacyUploadMover implements ApplicationRunner {

    static final String ORIGINALS_PREFIX = "images/";

    private final S3Client s3Client;
    private final String sourceBucket;
    private final String targetBucket;
    private final List<String> prefixes;

    public LegacyUploadMover(S3Client s3Client, PublicMediaStorage publicStorage,
                             PrivateMediaStorage privateStorage, ImageProcessingProperties imageProcessing) {
        this.s3Client = s3Client;
        this.sourceBucket = publicStorage.getBucketName();
        this.targetBucket = privateStorage.getBucketName();
        this.prefixes = new ArrayList<>(List.of(ORIGINALS_PREFIX));
        String thumbnails = imageProcessing.getThumbnailFolder();
        // A blank prefix would mean the whole bucket, posters included.
        if (thumbnails != null && !thumbnails.isBlank() && !prefixes.contains(thumbnails)) {
            prefixes.add(thumbnails);
        }
    }

    @Override
    public void run(ApplicationArguments args) {
        if (sourceBucket.equals(targetBucket)) {
            log.warn("lensbridge.storage.move-legacy-uploads is on, but there is no separate private "
                    + "bucket to move uploads to; set cloudflare.r2.private-bucket-name");
            return;
        }
        try {
            Result result = moveAll();
            log.info("Legacy uploads: moved {} object(s) from '{}' to '{}', {} failed",
                    result.moved, sourceBucket, targetBucket, result.failed);
        } catch (RuntimeException e) {
            // Startup goes on: the uploads stay where they are and the next start tries again.
            log.error("Legacy uploads could not be listed in '{}'; nothing more was moved", sourceBucket, e);
        }
    }

    Result moveAll() {
        Result result = new Result();
        for (String prefix : prefixes) {
            String token = null;
            do {
                ListObjectsV2Response page = s3Client.listObjectsV2(ListObjectsV2Request.builder()
                        .bucket(sourceBucket)
                        .prefix(prefix)
                        .continuationToken(token)
                        .build());
                for (S3Object object : page.contents()) {
                    if (move(object.key(), object.size())) result.moved++;
                    else result.failed++;
                }
                token = Boolean.TRUE.equals(page.isTruncated()) ? page.nextContinuationToken() : null;
            } while (token != null);
        }
        return result;
    }

    /** @return whether the object now lives only in the private bucket */
    boolean move(String key, long size) {
        try {
            if (sizeIn(targetBucket, key).orElse(-1) != size) {
                copy(key, size);
            }
            long copied = sizeIn(targetBucket, key).orElse(-1);
            if (copied != size) {
                log.error("Legacy upload {} is {} bytes in '{}' after copying, not {}; left in '{}'",
                        key, copied, targetBucket, size, sourceBucket);
                return false;
            }
            s3Client.deleteObject(DeleteObjectRequest.builder().bucket(sourceBucket).key(key).build());
            return true;
        } catch (RuntimeException e) {
            log.error("Could not move legacy upload {}; left in '{}': {}", key, sourceBucket, e.getMessage());
            return false;
        }
    }

    /** A server-side copy, or a streamed one where the store refuses to copy across buckets. */
    private void copy(String key, long size) {
        try {
            s3Client.copyObject(CopyObjectRequest.builder()
                    .sourceBucket(sourceBucket).sourceKey(key)
                    .destinationBucket(targetBucket).destinationKey(key)
                    .build());
        } catch (S3Exception e) {
            log.info("Server-side copy of {} refused ({}); streaming it instead", key, e.getMessage());
            try (ResponseInputStream<GetObjectResponse> in = s3Client.getObject(
                    GetObjectRequest.builder().bucket(sourceBucket).key(key).build())) {
                s3Client.putObject(PutObjectRequest.builder()
                                .bucket(targetBucket).key(key)
                                .contentType(in.response().contentType())
                                .contentLength(size)
                                .build(),
                        RequestBody.fromInputStream(in, size));
            } catch (java.io.IOException io) {
                throw new java.io.UncheckedIOException(io);
            }
        }
    }

    private OptionalLong sizeIn(String bucket, String key) {
        try {
            return OptionalLong.of(s3Client.headObject(
                    HeadObjectRequest.builder().bucket(bucket).key(key).build()).contentLength());
        } catch (NoSuchKeyException e) {
            return OptionalLong.empty();
        } catch (S3Exception e) {
            if (e.statusCode() == 404) return OptionalLong.empty();
            throw e;
        }
    }

    static final class Result {
        int moved;
        int failed;
    }
}
