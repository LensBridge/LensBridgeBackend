package com.ibrasoft.lensbridge.service;

import lombok.extern.slf4j.Slf4j;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import org.springframework.web.multipart.MultipartFile;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;

/**
 * A client for one R2 bucket. It is not a bean itself: {@link com.ibrasoft.lensbridge.config.R2Config}
 * makes one {@link PublicMediaStorage} and one {@link PrivateMediaStorage}, and each service asks
 * for the one it means by type, so nothing can reach the wrong bucket by injecting this class.
 */
@Slf4j
public abstract class R2StorageService {

    private final S3Client s3Client;
    private final String bucketName;
    /**
     * Bucket names that may lead the path of a stored path-style URL, so {@link #extractObjectKey}
     * can strip them. The private store also knows the public bucket, where uploads lived before
     * the split.
     */
    private final Set<String> pathStyleBucketNames;

    protected R2StorageService(S3Client s3Client, String bucketName, Set<String> pathStyleBucketNames) {
        this.s3Client = s3Client;
        this.bucketName = bucketName;
        this.pathStyleBucketNames = Set.copyOf(pathStyleBucketNames);
    }

    /** The bucket this client reads and writes. */
    public String getBucketName() {
        return bucketName;
    }

    /**
     * Upload an object directly to R2.
     *
     * This should generally only be used internally
     * for backend-generated objects like thumbnails,
     * transcoded media, exports, etc.
     *
     * User uploads should use presigned URLs instead.
     */
    public void putObject(
            String objectKey,
            InputStream inputStream,
            long contentLength,
            String contentType
    ) {

        PutObjectRequest request = PutObjectRequest.builder()
                .bucket(bucketName)
                .key(objectKey)
                .contentLength(contentLength)
                .contentType(contentType)
                .build();

        s3Client.putObject(
                request,
                RequestBody.fromInputStream(inputStream, contentLength)
        );

        log.info("Uploaded object to R2: {}", objectKey);
    }

    /**
     * Delete an object.
     */
    public void deleteObject(String objectKey) {

        DeleteObjectRequest request = DeleteObjectRequest.builder()
                .bucket(bucketName)
                .key(objectKey)
                .build();

        s3Client.deleteObject(request);

        log.info("Deleted object from R2: {}", objectKey);
    }

    /**
     * Check whether an object exists.
     */
    public boolean objectExists(String objectKey) {

        try {

            HeadObjectRequest request = HeadObjectRequest.builder()
                    .bucket(bucketName)
                    .key(objectKey)
                    .build();

            s3Client.headObject(request);

            return true;

        } catch (NoSuchKeyException e) {

            return false;

        } catch (Exception e) {

            log.error(
                    "Failed checking object existence: {}",
                    objectKey,
                    e
            );

            return false;
        }
    }

    /**
     * Retrieve object metadata.
     */
    public R2ObjectMetadata getObjectMetadata(String objectKey) {

        HeadObjectRequest request = HeadObjectRequest.builder()
                .bucket(bucketName)
                .key(objectKey)
                .build();

        HeadObjectResponse response =
                s3Client.headObject(request);

        return new R2ObjectMetadata(
                objectKey,
                response.contentLength(),
                response.contentType(),
                response.eTag(),
                response.lastModified(),
                response.metadata()
        );
    }

    /**
     * Extract object key from URL or return original.
     */
    public String extractObjectKey(String value) {

        if (value == null || value.isBlank()) {
            return null;
        }

        if (!value.startsWith("http")) {
            return value;
        }

        try {

            URI uri = URI.create(value);

            String path = uri.getPath();

            if (path == null || path.isBlank()) {
                return null;
            }

            if (path.startsWith("/")) {
                path = path.substring(1);
            }

            for (String bucket : pathStyleBucketNames) {
                if (path.startsWith(bucket + "/")) {
                    return path.substring(bucket.length() + 1);
                }
            }

            return path;

        } catch (Exception e) {

            log.error("Failed extracting object key", e);

            return null;
        }
    }

    /**
     * Upload an image file from a MultipartFile directly to R2.
     * Used for backend-initiated uploads (e.g. poster images).
     */
    public String uploadImage(String key, MultipartFile file) throws IOException {
        putObject(key, file.getInputStream(), file.getSize(), file.getContentType());
        return key;
    }

    /**
     * Download object bytes from R2.
     */
    public byte[] getObjectBytes(String objectKey) throws IOException {
        GetObjectRequest getRequest = GetObjectRequest.builder()
                .bucket(bucketName)
                .key(objectKey)
                .build();
        try (ResponseInputStream<GetObjectResponse> stream = s3Client.getObject(getRequest)) {
            return stream.readAllBytes();
        }
    }

    /**
     * Download an object's bytes together with its stored content type (may be null).
     */
    public R2Object getObject(String objectKey) throws IOException {
        GetObjectRequest getRequest = GetObjectRequest.builder()
                .bucket(bucketName)
                .key(objectKey)
                .build();
        try (ResponseInputStream<GetObjectResponse> stream = s3Client.getObject(getRequest)) {
            return new R2Object(objectKey, stream.readAllBytes(), stream.response().contentType());
        }
    }

    /**
     * Compute the SHA-256 hex digest of a stored object.
     * <p>
     * Streamed through the digest so a large upload (the admin limit is in the GB) never
     * has to fit in the heap.
     */
    public String calculateSha256Hash(String objectKey) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        GetObjectRequest getRequest = GetObjectRequest.builder()
                .bucket(bucketName)
                .key(objectKey)
                .build();
        try (ResponseInputStream<GetObjectResponse> stream = s3Client.getObject(getRequest)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = stream.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /** An object's contents as downloaded. */
    public record R2Object(String objectKey, byte[] bytes, String contentType) {}

    /**
     * Lightweight immutable metadata DTO.
     */
    public record R2ObjectMetadata(
            String objectKey,
            long contentLength,
            String contentType,
            String etag,
            java.time.Instant lastModified,
            Map<String, String> metadata
    ) {}
}