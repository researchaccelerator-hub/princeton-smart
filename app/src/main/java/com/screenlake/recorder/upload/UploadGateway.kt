package com.screenlake.recorder.upload

import android.content.Context

/**
 * Where uploads go: loads the AWS credentials for an upload run and signs each file's upload URL.
 * [com.screenlake.recorder.services.RealUploadHandler] uses this instead of the AWS SDK, so the
 * Amplify 2.x migration (AC-1557 step 4.7) changes only the implementation, [S3UploadGateway].
 *
 * Failures are thrown as [AwsTransientException] (keep the files and retry later),
 * [CredentialExpiredException] (the participant has to sign in again) or
 * [AwsConfigurationException] (the SDK is not set up).
 */
interface UploadGateway {
    /** Loads credentials once for an upload run, re-logging in silently if they fail. */
    suspend fun prepareUploadSession(context: Context)

    /** After the upload target rejects a signed upload (401/403): sign in again and reload credentials. */
    suspend fun refreshUploadSession(context: Context)

    /**
     * A presigned PUT URL for [uploadPath], with the content type taken from [localPath]. Prepares
     * the session first if [prepareUploadSession] was not called.
     */
    suspend fun presignedUploadUrl(context: Context, localPath: String?, uploadPath: String): String
}
