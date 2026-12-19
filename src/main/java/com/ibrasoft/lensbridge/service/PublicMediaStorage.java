package com.ibrasoft.lensbridge.service;

import software.amazon.awssdk.services.s3.S3Client;

import java.util.Set;

/**
 * The bucket served to the world under {@code cloudflare.r2.public-url}: board posters, which
 * every board and USB kit fetches by plain URL. Anything stored here is public the moment it is
 * written, so nothing a person submits for moderation belongs here; that goes to
 * {@link PrivateMediaStorage}.
 */
public class PublicMediaStorage extends R2StorageService {

    private final String publicUrl;

    public PublicMediaStorage(S3Client s3Client, String bucketName, String publicUrl) {
        super(s3Client, bucketName, Set.of(bucketName));
        this.publicUrl = publicUrl;
    }

    /** The permanent public URL of an object in this bucket. */
    public String publicUrlFor(String objectKey) {
        String base = publicUrl.endsWith("/") ? publicUrl.substring(0, publicUrl.length() - 1) : publicUrl;
        return base + "/" + objectKey;
    }

    /**
     * Object key for a URL built as {@code <public-url>/<objectKey>}, the way poster images
     * are stored. Falls back to {@link #extractObjectKey} for anything else.
     */
    public String objectKeyFromPublicUrl(String url) {
        if (url != null && publicUrl != null && !publicUrl.isBlank()) {
            String prefix = publicUrl.endsWith("/") ? publicUrl : publicUrl + "/";
            if (url.startsWith(prefix)) {
                // A public-url configured with a trailing slash yields "<base>//<key>".
                String key = url.substring(prefix.length());
                while (key.startsWith("/")) key = key.substring(1);
                return key;
            }
        }
        return extractObjectKey(url);
    }
}
