package com.screenlake.recorder.upload

import android.content.Context
import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.model.PutObjectRequest
import aws.sdk.kotlin.services.s3.presigners.presignPutObject
import aws.smithy.kotlin.runtime.auth.awscredentials.Credentials
import aws.smithy.kotlin.runtime.auth.awscredentials.CredentialsProvider
import aws.smithy.kotlin.runtime.collections.Attributes
import com.amplifyframework.auth.AWSTemporaryCredentials
import com.amplifyframework.auth.AuthSession
import com.amplifyframework.auth.cognito.AWSCognitoAuthSession
import com.amplifyframework.auth.exceptions.SignedOutException
import com.amplifyframework.kotlin.core.Amplify
import com.screenlake.BuildConfig
import com.screenlake.recorder.authentication.AuthRecoveryManager
import com.screenlake.recorder.authentication.SignInOutcome
import com.screenlake.recorder.utilities.HardwareChecks
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/**
 * [UploadGateway] on Amplify Auth and the AWS SDK for Kotlin: the participant's Cognito identity
 * pool credentials, fetched once per upload run, sign a presigned S3 PUT URL per file.
 * The companion also builds the Amplify configuration.
 */
@Singleton
class S3UploadGateway @Inject constructor(private val authRecoveryManager: AuthRecoveryManager) : UploadGateway {

    /** The current batch's credentials; null until [prepareUploadSession] succeeds. */
    @Volatile
    private var batchCredentials: Credentials? = null

    /**
     * Bumped by [clearUploadSession]. A credential load that started before a sign-out finishes
     * after it, so it publishes its credentials only if this has not changed. Guarded by [sessionLock].
     */
    private var sessionGeneration = 0L
    private val sessionLock = Any()

    /** Presigns with [batchCredentials]. Signing is local, so this client makes no network calls. */
    private val s3Client: S3Client by lazy {
        S3Client {
            region = BuildConfig.AMAZON_REGION_NAME
            credentialsProvider = object : CredentialsProvider {
                override suspend fun resolve(attributes: Attributes): Credentials =
                    batchCredentials ?: throw AwsConfigurationException("Upload session was not prepared")
            }
        }
    }

    /** Network check; replaceable in tests. */
    internal var isOnline: (Context) -> Boolean = { HardwareChecks.isConnected(it) }

    /** Loads the signed-in participant's AWS credentials; replaceable in tests. */
    internal var loadCredentials: suspend () -> Credentials = { amplifyCredentials() }

    /**
     * Prepares one upload batch: loads AWS credentials once and signs every upload in the batch
     * with them, so a batch makes one credential call instead of one per file.
     *
     * Failures are sorted so only a real credential problem can end in a sign-out:
     * - offline, or a network or server error: [AwsTransientException], keep the files and retry.
     * - the credential call fails or hangs (bounded by a timeout): try a silent re-login with the
     *   stored credentials, then [CredentialExpiredException] if that does not help.
     */
    override suspend fun prepareUploadSession(context: Context) {
        // A failed prepare must not leave an earlier batch's (or account's) credentials in use.
        val generation = synchronized(sessionLock) {
            batchCredentials = null
            sessionGeneration
        }
        val credentials = try {
            acquireCredentials()
        } catch (error: Exception) {
            throwIfTransient(context, error)
            throwIfConfiguration(error)
            Timber.tag(TAG).w("Credential refresh failed before upload: ${error.javaClass.simpleName}")
            recoverWithSilentReauth(context, error)
        }
        publish(credentials, generation)
    }

    /** After AWS rejects a signed upload (401/403): sign in again silently and reload credentials. */
    override suspend fun refreshUploadSession(context: Context) {
        val generation = synchronized(sessionLock) { sessionGeneration }
        publish(recoverWithSilentReauth(context, null), generation)
    }

    /** Makes [credentials] the batch's, unless the session was cleared since the load started. */
    private fun publish(credentials: Credentials, generation: Long) {
        synchronized(sessionLock) {
            if (generation == sessionGeneration) {
                batchCredentials = credentials
                return
            }
        }
        throw AwsTransientException("The upload session was cleared (sign-out) while credentials were loading")
    }

    private suspend fun recoverWithSilentReauth(applicationContext: Context, cause: Throwable?): Credentials {
        if (!isOnline(applicationContext)) {
            throw AwsTransientException("Offline; silent reauth skipped", cause)
        }
        when (authRecoveryManager.attemptSilentReauth()) {
            SignInOutcome.SIGNED_IN -> Unit

            SignInOutcome.UNAVAILABLE ->
                throw AwsTransientException("Cognito unreachable or throttled during silent reauth", cause)

            SignInOutcome.REJECTED -> throw CredentialExpiredException(
                "Cognito credential refresh failed and silent reauth did not recover it.",
                cause
            )
        }
        return try {
            acquireCredentials()
        } catch (retryEx: Exception) {
            throwIfTransient(applicationContext, retryEx)
            throwIfConfiguration(retryEx)
            throw CredentialExpiredException("Cognito credentials still invalid after silent reauth.", retryEx)
        }
    }

    /**
     * The app's setup is at fault (see [UploadFailureClassifier.isConfigurationFailure]): not a
     * credential problem, so no silent re-login and nothing that counts toward a sign-out.
     */
    private fun throwIfConfiguration(error: Exception) {
        if (UploadFailureClassifier.isConfigurationFailure(error)) {
            throw AwsConfigurationException("Upload setup failed: ${error.javaClass.simpleName}", error)
        }
    }

    /** Offline, a network error or an AWS server or throttling error: retry later, not a credential problem. */
    private fun throwIfTransient(applicationContext: Context, error: Exception) {
        if (!isOnline(applicationContext) || UploadFailureClassifier.isNetworkFailure(error) ||
            UploadFailureClassifier.isServerFailure(error)
        ) {
            throw AwsTransientException("Credentials unavailable: offline or a network/server error", error)
        }
    }

    /**
     * Generates a presigned S3 PUT URL for [uploadPath], valid for one hour and signed with the
     * current batch's credentials (prepared on first use if [prepareUploadSession] was not
     * called). Only the host header is signed, so the upload may send any content type.
     *
     * @param context The application context.
     * @param localPath The local file path. Not part of the signature.
     * @param uploadPath The S3 key to upload to.
     * @return The presigned URL.
     */
    override suspend fun presignedUploadUrl(context: Context, localPath: String?, uploadPath: String): String {
        if (batchCredentials == null) {
            prepareUploadSession(context)
        }
        val request = PutObjectRequest {
            bucket = BuildConfig.AMAZON_BUCKET_NAME
            key = uploadPath
        }
        return try {
            // Signing is local; the timeout only guards against an unexpected stall.
            withTimeout(AWS_OPERATION_TIMEOUT_MS) {
                val url = s3Client.presignPutObject(request, PRESIGNED_URL_LIFETIME).url.toString()
                Timber.tag(TAG).d("Generated presigned URL for upload")
                url
            }
        } catch (timeoutEx: TimeoutCancellationException) {
            throw AwsTransientException("Presigned URL generation timed out", timeoutEx)
        } catch (e: Exception) {
            // A bucket, region or client setup error will not fix itself on retry.
            throwIfConfiguration(e)
            throw AwsTransientException("Presigned URL generation failed", e)
        }
    }

    override fun clearUploadSession() {
        synchronized(sessionLock) {
            sessionGeneration++
            batchCredentials = null
        }
    }

    private suspend fun acquireCredentials(): Credentials = withTimeout(AWS_OPERATION_TIMEOUT_MS) {
        loadCredentials()
    }

    companion object {
        /**
         * The Amplify configuration: Cognito user pool and identity pool. Uploads are presigned
         * with the AWS SDK for Kotlin, so there is no storage category.
         */
        fun buildAmplifyConfiguration(): String {
            val amplifyConfig = JSONObject()

            // Add the general metadata
            amplifyConfig.put("UserAgent", "aws-amplify-cli/2.0")
            amplifyConfig.put("Version", "1.0")

            // Add the auth plugin configuration
            val authPlugins = JSONObject()
            val awsCognitoAuthPlugin = JSONObject()
            awsCognitoAuthPlugin.put("UserAgent", "aws-amplify-cli/0.1.0")
            awsCognitoAuthPlugin.put("Version", "0.1.0")

            // IdentityManager
            awsCognitoAuthPlugin.put("IdentityManager", JSONObject().put("Default", JSONObject()))

            // CredentialsProvider
            val credentialsProvider = JSONObject()
            val cognitoIdentity = JSONObject()
            val cognitoIdentityDefault = JSONObject()
            cognitoIdentityDefault.put("PoolId", BuildConfig.COGNITO_IDENTITY_POOL_ID)
            cognitoIdentityDefault.put("Region", BuildConfig.AMAZON_REGION_NAME)
            cognitoIdentity.put("Default", cognitoIdentityDefault)
            credentialsProvider.put("CognitoIdentity", cognitoIdentity)
            awsCognitoAuthPlugin.put("CredentialsProvider", credentialsProvider)

            // CognitoUserPool
            val cognitoUserPool = JSONObject()
            val cognitoUserPoolDefault = JSONObject()
            cognitoUserPoolDefault.put("PoolId", BuildConfig.COGNITO_POOL_ID)
            cognitoUserPoolDefault.put("AppClientId", BuildConfig.COGNITO_APP_CLIENT_ID)
            cognitoUserPoolDefault.put("Region", BuildConfig.AMAZON_REGION_NAME)
            cognitoUserPool.put("Default", cognitoUserPoolDefault)
            awsCognitoAuthPlugin.put("CognitoUserPool", cognitoUserPool)

            // Auth
            val authDefault = JSONObject()
            authDefault.put("authenticationFlowType", "USER_SRP_AUTH")
            authDefault.put("socialProviders", JSONArray())
            authDefault.put("usernameAttributes", JSONArray().put("EMAIL"))
            authDefault.put("signupAttributes", JSONArray())
            val passwordProtectionSettings = JSONObject()
            passwordProtectionSettings.put("passwordPolicyMinLength", 8)
            passwordProtectionSettings.put(
                "passwordPolicyCharacters",
                JSONArray().put("REQUIRES_LOWERCASE")
                    .put("REQUIRES_UPPERCASE")
                    .put("REQUIRES_NUMBERS")
                    .put("REQUIRES_SYMBOLS")
            )
            authDefault.put("passwordProtectionSettings", passwordProtectionSettings)
            authDefault.put("mfaConfiguration", "OFF")
            authDefault.put("mfaTypes", JSONArray())
            authDefault.put("verificationMechanisms", JSONArray().put("EMAIL"))
            awsCognitoAuthPlugin.put("Auth", JSONObject().put("Default", authDefault))

            // Add awsCognitoAuthPlugin to plugins
            authPlugins.put("awsCognitoAuthPlugin", awsCognitoAuthPlugin)
            amplifyConfig.put("auth", JSONObject().put("plugins", authPlugins))

            return amplifyConfig.toString(4) // Pretty-print with 4-space indentation
        }

        /**
         * The identity pool credentials of the signed-in participant. Amplify refreshes expired
         * tokens itself; a session it cannot refresh comes back as the credential result's error,
         * which is thrown so the caller can sort it.
         */
        private suspend fun amplifyCredentials(): Credentials = credentialsFrom(Amplify.Auth.fetchAuthSession())

        /** The temporary AWS credentials in an Amplify session; throws if it has none. */
        internal fun credentialsFrom(authSession: AuthSession): Credentials {
            val session = authSession as? AWSCognitoAuthSession
                ?: throw AwsConfigurationException("Amplify returned a session without Cognito credentials")
            val result = session.awsCredentialsResult
            result.error?.let { throw it }
            // With guest access on, a signed-out session can still carry identity-pool (guest)
            // credentials. Uploads are signed only as the signed-in participant.
            if (!session.isSignedIn) throw SignedOutException()
            val credentials = result.value as? AWSTemporaryCredentials
                ?: throw AwsConfigurationException("Amplify returned no temporary AWS credentials")
            return Credentials(credentials.accessKeyId, credentials.secretAccessKey, credentials.sessionToken)
        }

        private val PRESIGNED_URL_LIFETIME = 1.hours
        private val TAG = S3UploadGateway::class.java.simpleName
        private const val AWS_OPERATION_TIMEOUT_MS = 15_000L
    }
}
