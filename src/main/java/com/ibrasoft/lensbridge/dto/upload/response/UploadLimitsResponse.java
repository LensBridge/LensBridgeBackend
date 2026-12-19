package com.ibrasoft.lensbridge.dto.upload.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * Response DTO for upload limits.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class UploadLimitsResponse {
    private String role;
    private long maxSizeBytes;
    private long maxSizeMB;
    private List<String> allowedContentTypes;
    private int dailyLimit;
    private long uploadsToday;
    private long uploadsRemaining;
    /**
     * False while new submissions are closed (lensbridge.media-submissions.enabled), so a client
     * can say so before anyone picks files; presign and complete answer 503 meanwhile.
     */
    private boolean submissionsOpen;
}
