package com.ibrasoft.lensbridge.model.upload;

/** Where a presigned upload is on its way to becoming an {@link Upload}. */
public enum PendingUploadStatus {
    /** A PUT URL was handed out; the client may upload and then complete. */
    ISSUED,
    /** A completion request holds it while it checks the stored object. */
    COMPLETING,
    /** It became the upload named by {@link PendingUpload#getUploadId()}. */
    COMPLETED,
    /** A completion found the object breaks a rule; the object was deleted. */
    REJECTED
}
