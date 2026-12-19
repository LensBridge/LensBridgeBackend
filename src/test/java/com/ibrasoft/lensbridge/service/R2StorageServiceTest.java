package com.ibrasoft.lensbridge.service;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * The public store (posters, read by the offline bundle) and the private store (people's
 * submissions, reached only by signed URL).
 */
class R2StorageServiceTest {

    private static final String ENDPOINT = "https://account.r2.cloudflarestorage.com";

    private final S3Client s3Client = mock(S3Client.class);
    private final PublicMediaStorage publicStore =
            new PublicMediaStorage(s3Client, "bucket", "https://cdn.example.com");
    private final PrivateMediaStorage privateStore =
            new PrivateMediaStorage(s3Client, mock(S3Presigner.class), "private", Set.of("bucket"), 42L);

    // ── public store ──────────────────────────────────────────────────────────

    @Test
    void objectKeyFromPublicUrlStripsThePublicPrefix() {
        assertThat(publicStore.objectKeyFromPublicUrl("https://cdn.example.com/posters/a b.jpg"))
                .isEqualTo("posters/a b.jpg");
    }

    @Test
    void objectKeyFromPublicUrlToleratesATrailingSlashOnThePublicUrl() {
        PublicMediaStorage store = new PublicMediaStorage(s3Client, "bucket", "https://cdn.example.com/");

        assertThat(store.objectKeyFromPublicUrl("https://cdn.example.com//posters/a.jpg"))
                .isEqualTo("posters/a.jpg");
    }

    @Test
    void objectKeyFromPublicUrlFallsBackToPathExtraction() {
        assertThat(publicStore.objectKeyFromPublicUrl("https://other.example.com/bucket/posters/a.jpg"))
                .isEqualTo("posters/a.jpg");
    }

    @Test
    void aPublicUrlIsTheBaseAndTheKeyWithOneSlashBetween() {
        assertThat(publicStore.publicUrlFor("poster-a.png")).isEqualTo("https://cdn.example.com/poster-a.png");
        assertThat(new PublicMediaStorage(s3Client, "bucket", "https://cdn.example.com/").publicUrlFor("poster-a.png"))
                .isEqualTo("https://cdn.example.com/poster-a.png");
    }

    @Test
    void aPublicUrlRoundTripsToItsKey() {
        assertThat(publicStore.objectKeyFromPublicUrl(publicStore.publicUrlFor("poster-a.png")))
                .isEqualTo("poster-a.png");
    }

    @Test
    void getObjectReturnsBytesAndContentType() throws Exception {
        byte[] bytes = "image".getBytes(StandardCharsets.UTF_8);
        when(s3Client.getObject(any(GetObjectRequest.class))).thenReturn(new ResponseInputStream<>(
                GetObjectResponse.builder().contentType("image/png").build(),
                AbortableInputStream.create(new ByteArrayInputStream(bytes))));

        R2StorageService.R2Object object = publicStore.getObject("posters/a.png");

        assertThat(object.objectKey()).isEqualTo("posters/a.png");
        assertThat(object.bytes()).isEqualTo(bytes);
        assertThat(object.contentType()).isEqualTo("image/png");
    }

    @Test
    void eachStoreReadsItsOwnBucket() throws Exception {
        org.mockito.ArgumentCaptor<GetObjectRequest> request = org.mockito.ArgumentCaptor.forClass(GetObjectRequest.class);
        storedBytes(new byte[0]);

        publicStore.getObjectBytes("poster-a.png");
        privateStore.getObjectBytes("images/a");

        org.mockito.Mockito.verify(s3Client, org.mockito.Mockito.times(2)).getObject(request.capture());
        assertThat(request.getAllValues()).extracting(GetObjectRequest::bucket).containsExactly("bucket", "private");
    }

    // ── shared helpers ────────────────────────────────────────────────────────

    private void storedBytes(byte[] bytes) {
        when(s3Client.getObject(any(GetObjectRequest.class))).thenAnswer(inv -> new ResponseInputStream<>(
                GetObjectResponse.builder().build(),
                AbortableInputStream.create(new ByteArrayInputStream(bytes))));
    }

    @Test
    void sha256IsComputedOverTheWholeObjectAcrossBufferBoundaries() throws Exception {
        byte[] bytes = new byte[3 * 64 * 1024 + 123]; // not a multiple of the read buffer
        new java.util.Random(7).nextBytes(bytes);
        storedBytes(bytes);

        String expected = java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(bytes));

        assertThat(privateStore.calculateSha256Hash("images/a")).isEqualTo(expected);
    }

    @Test
    void sha256OfAnEmptyObjectIsTheEmptyDigest() throws Exception {
        storedBytes(new byte[0]);

        assertThat(privateStore.calculateSha256Hash("images/a"))
                .isEqualTo("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
    }

    // ── private store ─────────────────────────────────────────────────────────

    @Test
    void exposesTheConfiguredUrlExpiry() {
        assertThat(privateStore.getUrlExpirationMinutes()).isEqualTo(42L);
    }

    /**
     * R2 checks a presigned signature only on its S3 endpoint; a custom domain ignores it and
     * serves the object to anyone. So a download URL must stay on the endpoint.
     */
    @Test
    void aSignedDownloadUrlStaysOnTheR2EndpointAndIsSigned() {
        S3Presigner presigner = S3Presigner.builder()
                .endpointOverride(URI.create(ENDPOINT))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("id", "secret")))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .region(Region.US_EAST_1)
                .build();
        PrivateMediaStorage store = new PrivateMediaStorage(s3Client, presigner, "private", Set.of("bucket"), 15L);

        URI url = URI.create(store.generatePresignedDownloadUrl("images/a"));

        assertThat(url.getHost()).isEqualTo("account.r2.cloudflarestorage.com");
        assertThat(url.getPath()).isEqualTo("/private/images/a");
        // 15 minutes; the SDK may round down to 899 seconds
        assertThat(url.getQuery()).contains("X-Amz-Signature=").containsPattern("X-Amz-Expires=(899|900)(&|$)");
    }

    @Test
    void aSignedUploadUrlTargetsThePrivateBucket() {
        S3Presigner presigner = S3Presigner.builder()
                .endpointOverride(URI.create(ENDPOINT))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("id", "secret")))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .region(Region.US_EAST_1)
                .build();
        PrivateMediaStorage store = new PrivateMediaStorage(s3Client, presigner, "private", Set.of("bucket"), 15L);

        URI url = URI.create(store.generatePresignedUploadUrl("images/a", "image/jpeg", 2048));

        assertThat(url.getHost()).isEqualTo("account.r2.cloudflarestorage.com");
        assertThat(url.getPath()).isEqualTo("/private/images/a");
    }

    @Test
    void anUnapprovedFileIsOnlySignedForAdmins() {
        assertThatThrownBy(() -> privateStore.getSecureUrlForStoredFile("images/a", false, false))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> privateStore.getSecureThumbnailUrlOrOriginal("images/a", null, false, false))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void theThumbnailUrlFallsBackToTheOriginalUntilTheThumbnailExists() {
        PrivateMediaStorage spy = spy(privateStore);
        doReturn("signed:images/a").when(spy).generatePresignedDownloadUrl("images/a");
        doReturn("signed:thumbnails/a").when(spy).generatePresignedDownloadUrl("thumbnails/a");

        assertThat(spy.getSecureThumbnailUrlOrOriginal("images/a", "thumbnails/a", true, false))
                .isEqualTo("signed:thumbnails/a");
        assertThat(spy.getSecureThumbnailUrlOrOriginal("images/a", null, true, false))
                .isEqualTo("signed:images/a");
        assertThat(spy.getSecureThumbnailUrlOrOriginal("images/a", " ", true, false))
                .isEqualTo("signed:images/a");
    }

    /** Older rows may hold a full path-style URL, naming the public bucket uploads used to live in. */
    @Test
    void aStoredFileUrlMayBeAKeyOrAFullUrlNamingEitherBucket() {
        PrivateMediaStorage spy = spy(privateStore);
        doReturn("signed").when(spy).generatePresignedDownloadUrl("images/a");

        assertThat(spy.getSecureUrlForStoredFile("images/a", true, false)).isEqualTo("signed");
        assertThat(spy.getSecureUrlForStoredFile("https://x.example/bucket/images/a", true, false)).isEqualTo("signed");
        assertThat(spy.getSecureUrlForStoredFile("https://x.example/private/images/a", true, false)).isEqualTo("signed");
        assertThat(spy.getSecureUrlForStoredFile("https://cdn.example.com/images/a", true, false)).isEqualTo("signed");
    }
}
