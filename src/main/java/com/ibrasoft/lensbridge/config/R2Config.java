package com.ibrasoft.lensbridge.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import com.ibrasoft.lensbridge.service.PrivateMediaStorage;
import com.ibrasoft.lensbridge.service.PublicMediaStorage;

import java.net.URI;
import java.util.Set;

/**
 * Cloudflare R2: the S3 client and presigner, and the two buckets built on them.
 * <ul>
 *   <li>{@code cloudflare.r2.bucket-name}: the <em>public</em> bucket, served under
 *       {@code cloudflare.r2.public-url}. Board posters live here.</li>
 *   <li>{@code cloudflare.r2.private-bucket-name}: the <em>private</em> bucket, with no public
 *       access. People's media submissions live here and are only reached by signed URL.</li>
 * </ul>
 * Without a private bucket, submissions fall back to the public bucket, as they were stored
 * before the split, and a warning says so at startup: there, anyone who learns an object key
 * can fetch the file, approved or not.
 */
@Configuration
@Slf4j
public class R2Config {

    @Value("${cloudflare.r2.access-key-id}")
    private String accessKeyId;

    @Value("${cloudflare.r2.secret-access-key}")
    private String secretAccessKey;

    @Value("${cloudflare.r2.endpoint}")
    private String endpoint;

    @Value("${cloudflare.r2.bucket-name}")
    private String publicBucketName;

    @Value("${cloudflare.r2.private-bucket-name:}")
    private String privateBucketName;

    @Value("${cloudflare.r2.public-url:}")
    private String publicUrl;

    @Value("${cloudflare.r2.url-expiration-minutes:15}")
    private long urlExpirationMinutes;

    // Spring infers close() as the destroy method of both beans, so no manual shutdown hook.
    @Bean
    public S3Client s3Client() {
        AwsBasicCredentials credentials = AwsBasicCredentials.create(accessKeyId, secretAccessKey);
        String normalizedEndpoint = normalizeEndpoint(endpoint);
        S3Configuration s3Config = S3Configuration.builder()
                .pathStyleAccessEnabled(true) // Cloudflare R2 requires path-style access
                .build();

        S3Client client = S3Client.builder()
                .endpointOverride(URI.create(normalizedEndpoint))
                .credentialsProvider(StaticCredentialsProvider.create(credentials))
                .serviceConfiguration(s3Config)
                .region(Region.US_EAST_1)
                .build();

        log.info("S3Client initialized for R2 endpoint: {}", normalizedEndpoint);
        return client;
    }

    @Bean
    public S3Presigner s3Presigner() {
        AwsBasicCredentials credentials = AwsBasicCredentials.create(accessKeyId, secretAccessKey);
        String normalizedEndpoint = normalizeEndpoint(endpoint);
        S3Configuration s3Config = S3Configuration.builder()
                .pathStyleAccessEnabled(true)
                .build();

        S3Presigner presigner = S3Presigner.builder()
                .endpointOverride(URI.create(normalizedEndpoint))
                .credentialsProvider(StaticCredentialsProvider.create(credentials))
                .serviceConfiguration(s3Config)
                .region(Region.US_EAST_1)
                .build();

        log.info("S3Presigner initialized for R2 endpoint: {}", normalizedEndpoint);
        return presigner;
    }

    @Bean
    public PublicMediaStorage publicMediaStorage(S3Client s3Client) {
        return new PublicMediaStorage(s3Client, publicBucketName, publicUrl);
    }

    @Bean
    public PrivateMediaStorage privateMediaStorage(S3Client s3Client, S3Presigner presigner) {
        String bucket = resolvePrivateBucket(privateBucketName, publicBucketName);
        if (bucket.equals(publicBucketName)) {
            log.warn("Media submissions are stored in the public bucket '{}': anyone who learns an "
                    + "object key can fetch the file, approved or not. Set "
                    + "cloudflare.r2.private-bucket-name (CLOUDFLARE_R2_PRIVATE_BUCKET_NAME) to a "
                    + "bucket with no public access.", publicBucketName);
        } else {
            log.info("Media submissions are stored in the private bucket '{}'", bucket);
        }
        return new PrivateMediaStorage(s3Client, presigner, bucket, Set.of(publicBucketName),
                urlExpirationMinutes);
    }

    /** The private bucket, or the public one when none is configured. */
    static String resolvePrivateBucket(String privateBucket, String publicBucket) {
        return privateBucket == null || privateBucket.isBlank() ? publicBucket : privateBucket.trim();
    }

    private String normalizeEndpoint(String ep) {
        if (ep == null) return null;
        String trimmed = ep.trim();
        return trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    }
}
