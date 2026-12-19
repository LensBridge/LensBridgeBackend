package com.ibrasoft.lensbridge.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class R2ConfigTest {

    @Test
    void submissionsUseThePrivateBucketWhenOneIsConfigured() {
        assertThat(R2Config.resolvePrivateBucket("media-private", "media")).isEqualTo("media-private");
        assertThat(R2Config.resolvePrivateBucket(" media-private ", "media")).isEqualTo("media-private");
    }

    /** Deployments from before the split keep working, on the public bucket, with a warning. */
    @Test
    void withoutAPrivateBucketSubmissionsFallBackToThePublicOne() {
        assertThat(R2Config.resolvePrivateBucket(null, "media")).isEqualTo("media");
        assertThat(R2Config.resolvePrivateBucket("", "media")).isEqualTo("media");
        assertThat(R2Config.resolvePrivateBucket("  ", "media")).isEqualTo("media");
    }
}
