package com.ibrasoft.lensbridge.service;

import com.ibrasoft.lensbridge.config.ImageProcessingProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CopyObjectRequest;
import software.amazon.awssdk.services.s3.model.CopyObjectResponse;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Moving pre-split submissions from the public bucket to the private one. */
class LegacyUploadMoverTest {

    private static final int PAGE = 2;

    private final S3Client s3 = mock(S3Client.class);
    /** bucket name to key to size */
    private final Map<String, Map<String, Long>> buckets = Map.of(
            "public", new TreeMap<>(), "private", new TreeMap<>());
    private boolean refuseServerSideCopy;
    private final ImageProcessingProperties imageProcessing = new ImageProcessingProperties();

    @BeforeEach
    void setUp() {
        imageProcessing.setThumbnailFolder("thumbnails/");

        when(s3.listObjectsV2(any(ListObjectsV2Request.class))).thenAnswer(inv -> {
            ListObjectsV2Request r = inv.getArgument(0);
            // Like S3, a continuation token is a position in key order (here, the last key
            // returned), so deleting keys already listed does not shift the next page.
            List<String> keys = buckets.get(r.bucket()).keySet().stream()
                    .filter(k -> k.startsWith(r.prefix()))
                    .filter(k -> r.continuationToken() == null || k.compareTo(r.continuationToken()) > 0)
                    .toList();
            List<String> page = keys.subList(0, Math.min(PAGE, keys.size()));
            boolean truncated = keys.size() > page.size();
            return ListObjectsV2Response.builder()
                    .contents(page.stream()
                            .map(k -> S3Object.builder().key(k).size(buckets.get(r.bucket()).get(k)).build())
                            .toList())
                    .isTruncated(truncated)
                    .nextContinuationToken(truncated ? page.get(page.size() - 1) : null)
                    .build();
        });
        when(s3.headObject(any(HeadObjectRequest.class))).thenAnswer(inv -> {
            HeadObjectRequest r = inv.getArgument(0);
            Long size = buckets.get(r.bucket()).get(r.key());
            if (size == null) throw NoSuchKeyException.builder().statusCode(404).build();
            return HeadObjectResponse.builder().contentLength(size).build();
        });
        when(s3.copyObject(any(CopyObjectRequest.class))).thenAnswer(inv -> {
            if (refuseServerSideCopy) throw S3Exception.builder().statusCode(501).message("NotImplemented").build();
            CopyObjectRequest r = inv.getArgument(0);
            buckets.get(r.destinationBucket()).put(r.destinationKey(), buckets.get(r.sourceBucket()).get(r.sourceKey()));
            return CopyObjectResponse.builder().build();
        });
        when(s3.getObject(any(GetObjectRequest.class))).thenAnswer(inv -> {
            GetObjectRequest r = inv.getArgument(0);
            byte[] bytes = new byte[buckets.get(r.bucket()).get(r.key()).intValue()];
            return new ResponseInputStream<>(GetObjectResponse.builder().contentType("image/jpeg").build(),
                    AbortableInputStream.create(new ByteArrayInputStream(bytes)));
        });
        when(s3.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenAnswer(inv -> {
            PutObjectRequest r = inv.getArgument(0);
            buckets.get(r.bucket()).put(r.key(), r.contentLength());
            return PutObjectResponse.builder().build();
        });
        when(s3.deleteObject(any(DeleteObjectRequest.class))).thenAnswer(inv -> {
            DeleteObjectRequest r = inv.getArgument(0);
            buckets.get(r.bucket()).remove(r.key());
            return null;
        });
    }

    private LegacyUploadMover mover(String privateBucket) {
        return new LegacyUploadMover(s3,
                new PublicMediaStorage(s3, "public", "https://media.example"),
                new PrivateMediaStorage(s3, mock(S3Presigner.class), privateBucket, Set.of("public"), 15),
                imageProcessing);
    }

    @Test
    void movesOriginalsAndThumbnailsAcrossPagesAndLeavesPostersAlone() {
        Map<String, Long> pub = buckets.get("public");
        pub.put("images/a", 10L);
        pub.put("images/b", 20L);
        pub.put("images/c", 30L); // a third original forces a second page
        pub.put("thumbnails/a", 1L);
        pub.put("poster-x.png", 99L);

        LegacyUploadMover.Result result = mover("private").moveAll();

        assertThat(result.moved).isEqualTo(4);
        assertThat(result.failed).isZero();
        assertThat(buckets.get("private")).containsOnlyKeys("images/a", "images/b", "images/c", "thumbnails/a");
        assertThat(buckets.get("private")).containsEntry("images/c", 30L);
        assertThat(pub).containsOnlyKeys("poster-x.png");
    }

    @Test
    void anObjectAlreadyMovedIsNotCopiedAgainButIsRemovedFromThePublicBucket() {
        buckets.get("public").put("images/a", 10L);
        buckets.get("private").put("images/a", 10L);

        assertThat(mover("private").moveAll().moved).isEqualTo(1);

        verify(s3, never()).copyObject(any(CopyObjectRequest.class));
        assertThat(buckets.get("public")).isEmpty();
    }

    @Test
    void aCopyThatDoesNotMatchInSizeLeavesTheOriginalInPlace() {
        buckets.get("public").put("images/a", 10L);
        when(s3.copyObject(any(CopyObjectRequest.class))).thenAnswer(inv -> {
            buckets.get("private").put("images/a", 3L); // truncated
            return CopyObjectResponse.builder().build();
        });

        LegacyUploadMover.Result result = mover("private").moveAll();

        assertThat(result.failed).isEqualTo(1);
        assertThat(buckets.get("public")).containsEntry("images/a", 10L);
    }

    @Test
    void aRefusedServerSideCopyIsStreamedInstead() {
        refuseServerSideCopy = true;
        buckets.get("public").put("images/a", 10L);

        assertThat(mover("private").moveAll().moved).isEqualTo(1);

        assertThat(buckets.get("private")).containsEntry("images/a", 10L);
        assertThat(buckets.get("public")).isEmpty();
    }

    @Test
    void withoutASeparatePrivateBucketNothingMoves() {
        buckets.get("public").put("images/a", 10L);

        mover("public").run(null);

        verify(s3, never()).listObjectsV2(any(ListObjectsV2Request.class));
        assertThat(buckets.get("public")).containsKey("images/a");
    }

    /** A blank thumbnail folder must not turn into "move the whole bucket". */
    @Test
    void aBlankThumbnailFolderIsNotAPrefix() {
        imageProcessing.setThumbnailFolder("");
        buckets.get("public").put("images/a", 10L);
        buckets.get("public").put("poster-x.png", 99L);

        mover("private").moveAll();

        assertThat(buckets.get("public")).containsOnlyKeys("poster-x.png");
    }

    @Test
    void aListingFailureDoesNotStopStartup() {
        when(s3.listObjectsV2(any(ListObjectsV2Request.class))).thenThrow(S3Exception.builder().statusCode(403).build());

        mover("private").run(null); // logs, does not throw
    }
}
