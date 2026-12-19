package com.ibrasoft.lensbridge.service;

import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest;

import java.time.Duration;
import java.util.Set;

/**
 * The bucket for people's media submissions: the originals and their thumbnails.
 * <p>
 * This bucket must have no public access: no custom domain and no {@code r2.dev} URL. Its
 * objects are reached only through the short-lived signed URLs made here, which R2 checks on its
 * S3 endpoint. That is what makes "not approved yet" mean "not viewable" rather than merely
 * "not linked".
 */
public class PrivateMediaStorage extends R2StorageService {

    private final S3Presigner presigner;
    private final long urlExpirationMinutes;

    /**
     * @param legacyBucketNames buckets whose names may lead a stored path-style URL, so
     *                          {@link #extractObjectKey} can strip them (uploads lived in the
     *                          public bucket before the split)
     */
    public PrivateMediaStorage(S3Client s3Client, S3Presigner presigner, String bucketName,
            Set<String> legacyBucketNames, long urlExpirationMinutes) {
        super(s3Client, bucketName, union(bucketName, legacyBucketNames));
        this.presigner = presigner;
        this.urlExpirationMinutes = urlExpirationMinutes;
    }

    private static Set<String> union(String bucketName, Set<String> others) {
        java.util.Set<String> all = new java.util.HashSet<>(others);
        all.add(bucketName);
        return all;
    }

    /**
     * A presigned PUT the client uploads straight to R2 with. Content type and length are
     * signed into it, so the client cannot store something larger or of another type.
     */
    public String generatePresignedUploadUrl(String objectKey, String contentType, long contentLength) {
        PutObjectRequest putRequest = PutObjectRequest.builder()
                .bucket(getBucketName())
                .key(objectKey)
                .contentType(contentType)
                .contentLength(contentLength)
                .build();

        return presigner.presignPutObject(PutObjectPresignRequest.builder()
                        .signatureDuration(Duration.ofMinutes(urlExpirationMinutes))
                        .putObjectRequest(putRequest)
                        .build())
                .url()
                .toString();
    }

    /**
     * A signed, temporary download URL.
     * <p>
     * It stays on the R2 S3 endpoint. R2 checks presigned signatures only there: a custom
     * domain ignores them and serves the object to anyone, so a signed URL moved onto one is not
     * a private URL any more.
     */
    public String generatePresignedDownloadUrl(String objectKey) {
        GetObjectRequest getRequest = GetObjectRequest.builder()
                .bucket(getBucketName())
                .key(objectKey)
                .build();

        return presigner.presignGetObject(GetObjectPresignRequest.builder()
                        .signatureDuration(Duration.ofMinutes(urlExpirationMinutes))
                        .getObjectRequest(getRequest)
                        .build())
                .url()
                .toString();
    }

    /** How long the signed URLs this store hands out stay valid, in minutes. */
    public long getUrlExpirationMinutes() {
        return urlExpirationMinutes;
    }

    /**
     * Generate a presigned download URL for an object, with access control.
     * Throws SecurityException if the content is unapproved and the caller is not admin.
     */
    public String getSecureUrl(String objectKey, boolean approved, boolean isAdmin) {
        if (!approved && !isAdmin) {
            throw new SecurityException("Access denied: content is not approved");
        }
        return generatePresignedDownloadUrl(objectKey);
    }

    /**
     * Generate a presigned download URL for a thumbnail, with access control.
     */
    public String getSecureThumbnailUrl(String thumbnailKey, boolean approved, boolean isAdmin) {
        if (!approved && !isAdmin) {
            throw new SecurityException("Access denied: content is not approved");
        }
        return generatePresignedDownloadUrl(thumbnailKey);
    }

    /**
     * Signed URL for an upload's {@code fileUrl} column, which holds either a bare object key
     * or a full URL. Same access control as {@link #getSecureUrl}.
     */
    public String getSecureUrlForStoredFile(String fileUrl, boolean approved, boolean isAdmin) {
        return getSecureUrl(extractObjectKey(fileUrl), approved, isAdmin);
    }

    /**
     * Signed URL for an upload's thumbnail, falling back to the full-size file while the
     * thumbnail has not been generated yet (it is produced asynchronously after completion).
     */
    public String getSecureThumbnailUrlOrOriginal(String fileUrl, String thumbnailKey,
            boolean approved, boolean isAdmin) {
        if (thumbnailKey != null && !thumbnailKey.isBlank()) {
            return getSecureThumbnailUrl(thumbnailKey, approved, isAdmin);
        }
        return getSecureUrlForStoredFile(fileUrl, approved, isAdmin);
    }
}
