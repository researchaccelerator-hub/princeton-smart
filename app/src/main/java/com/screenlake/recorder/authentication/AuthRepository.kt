package com.screenlake.recorder.authentication

import com.amplifyframework.auth.AuthCategoryBehavior
import com.amplifyframework.auth.AuthException
import com.amplifyframework.auth.AuthUserAttributeKey
import com.amplifyframework.auth.cognito.exceptions.invalidstate.SignedInException
import com.amplifyframework.auth.cognito.exceptions.service.PasswordResetRequiredException
import com.amplifyframework.auth.cognito.exceptions.service.UserNotConfirmedException
import com.amplifyframework.auth.cognito.options.AWSCognitoAuthSignInOptions
import com.amplifyframework.auth.cognito.options.AuthFlowType
import com.amplifyframework.auth.cognito.result.AWSCognitoAuthSignOutResult
import com.amplifyframework.auth.options.AuthSignUpOptions
import com.amplifyframework.auth.result.AuthSignOutResult
import com.amplifyframework.auth.result.step.AuthSignInStep
import com.screenlake.di.ApplicationScope
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

/** The outcome of a Cognito account call: it worked, or it failed with an error to show the participant. */
sealed interface AuthResult {
    object Success : AuthResult

    data class Failure(val error: Exception) : AuthResult
}

/** Cognito asked for a sign-in step the app has no screen for (MFA, a new password and so on). */
class UnsupportedSignInStepException(val step: AuthSignInStep) :
    Exception("Sign-in needs a step the app does not handle: $step")

/** The outcome of a sign-in. Only [Done] signs the participant in; the app handles no other next step. */
sealed interface SignInResult {
    /** Signed in. [nextStep] describes Cognito's answer, for the log. */
    data class Done(val nextStep: String) : SignInResult

    /**
     * Cognito asked for another step. No longer returned by [AuthRepository.signIn], which turns
     * every such step into [UserNotConfirmed] or [Failure]; kept until the screens stop matching it.
     */
    data class NextStep(val nextStep: String) : SignInResult

    /** The account exists but its email was never confirmed. */
    data class UserNotConfirmed(val error: Exception) : SignInResult

    data class Failure(val error: Exception) : SignInResult
}

/**
 * The participant's Cognito account: sign-up and its confirmation code, sign-in, password reset
 * and sign-out. Screens and [CloudAuthentication] use this instead of calling Amplify, so a
 * change of SDK changes only the implementation.
 *
 * Checking the current session stays in [com.screenlake.data.repository.AmplifyRepository], and
 * the silent re-login in [CognitoSessionAuthenticator].
 */
interface AuthRepository {
    suspend fun signUp(email: String, password: String): AuthResult

    suspend fun confirmSignUp(email: String, code: String): AuthResult

    suspend fun resendSignUpCode(email: String): AuthResult

    /**
     * Signs in with SRP, the flow the app's Amplify configuration also sets as the default. If a
     * session is already open on the phone, it is signed out locally first.
     */
    suspend fun signIn(email: String, password: String): SignInResult = signIn(email, password, null)

    /**
     * [signIn], refused without calling Amplify (as signed out while signing in) if a sign-out was
     * asked for after [expectedGeneration] was read from [currentSignOutGeneration]. A silent
     * re-login reads it before the stored credentials, so credentials read before a logout are
     * never used after it. Null: no such check, as for a login the participant typed.
     */
    suspend fun signIn(email: String, password: String, expectedGeneration: Long?): SignInResult

    /** How many sign-outs have been asked for; see [signIn]'s expectedGeneration. */
    fun currentSignOutGeneration(): Long

    suspend fun resetPassword(email: String): AuthResult

    /** Sets [newPassword] for [email] with the [code] that [resetPassword] sent. */
    suspend fun confirmResetPassword(email: String, newPassword: String, code: String): AuthResult

    suspend fun signOut(): AuthResult
}

/** [AuthRepository] on Amplify 2.x's callback API. */
@Singleton
class AmplifyAuthRepository @Inject constructor(
    private val auth: AuthCategoryBehavior,
    @ApplicationScope private val appScope: CoroutineScope
) : AuthRepository {

    /**
     * Sign-in (with its retry) and sign-out run one at a time, in the order they were asked for,
     * so a sign-out cannot finish in the middle of a sign-in that then signs the old participant
     * back in, and a sign-in asked for after a sign-out always runs after it. [sessionTail] is the
     * last operation queued; each new one waits for it. Guarded by [queueLock].
     */
    private var sessionTail: Job? = null

    /** Test seam: runs inside the queue step, between [underSessionLock]'s reserve and enqueue. */
    internal var afterReserve: () -> Unit = {}
    private val queueLock = Any()

    /**
     * Bumped as soon as a sign-out is asked for. A sign-in started before that (a silent re-login
     * waiting for the lock, say) gives up instead of signing in after the participant signed out.
     */
    private val signOutGeneration = AtomicLong()

    override suspend fun signUp(email: String, password: String): AuthResult =
        call("Sign up result") { onSuccess, onError ->
            val options = AuthSignUpOptions.builder().userAttribute(AuthUserAttributeKey.email(), email).build()
            auth.signUp(email, password, options, { onSuccess(it) }, onError)
        }

    override suspend fun confirmSignUp(email: String, code: String): AuthResult =
        call("Confirmed sign up") { onSuccess, onError ->
            auth.confirmSignUp(email, code, { onSuccess(it) }, onError)
        }

    override suspend fun resendSignUpCode(email: String): AuthResult =
        call("Code was sent again") { onSuccess, onError ->
            auth.resendSignUpCode(email, { onSuccess(it) }, onError)
        }

    override fun currentSignOutGeneration(): Long = signOutGeneration.get()

    override suspend fun signIn(email: String, password: String, expectedGeneration: Long?): SignInResult {
        // The sign-out count is read in the same step that takes the place in the queue, so no
        // sign-out can come between them. A count that moved since the caller's read means a
        // sign-out came after the caller read its credentials.
        val reserve = {
            val generation = signOutGeneration.get()
            generation.takeIf { expectedGeneration == null || it == expectedGeneration }
        }
        return underSessionLock(skipIfAbandoned = true, reserve = reserve) { generation ->
            if (generation == null) return@underSessionLock signedOutMeanwhile()
            if (signOutGeneration.get() != generation) return@underSessionLock signedOutMeanwhile()
            // A logout asked for while Amplify answered wins, even over a successful sign-in: the
            // caller must not keep credentials the logout cleared. The queued logout then closes
            // the session Amplify just opened.
            val result = signInOnce(email, password)
            if (signOutGeneration.get() != generation) return@underSessionLock signedOutMeanwhile()
            if (result !is SignInResult.Failure || result.error !is SignedInException) return@underSessionLock result
            // Amplify 2.x refuses a sign-in while a session is open (Amplify 1.x replaced it). That
            // session is stale, or the caller would not be signing in, so close it on the phone.
            log("A session is already open; signing it out locally first")
            if (signOutResult() is AWSCognitoAuthSignOutResult.FailedSignOut) return@underSessionLock result
            if (signOutGeneration.get() != generation) return@underSessionLock signedOutMeanwhile()
            val retried = signInOnce(email, password)
            if (signOutGeneration.get() != generation) signedOutMeanwhile() else retried
        }
    }

    private fun signedOutMeanwhile(): SignInResult {
        log("The participant signed out while this sign-in was waiting; not signing in")
        return SignInResult.Failure(SignedOutWhileSigningInException())
    }

    /**
     * Amplify 2.x answers some sign-ins with a next step where 1.x threw: an unconfirmed
     * account is CONFIRM_SIGN_UP (1.x: UserNotConfirmedException) and a required reset is
     * RESET_PASSWORD (1.x: PasswordResetRequiredException). Those map to what the exceptions
     * produced, so an unconfirmed participant still reaches the confirm-email screen. The app
     * has no screen for any other step, so those fail with an error the screen shows.
     */
    internal fun signInResultFor(step: AuthSignInStep, description: String): SignInResult = when (step) {
        AuthSignInStep.DONE -> SignInResult.Done(description)

        AuthSignInStep.CONFIRM_SIGN_UP ->
            SignInResult.UserNotConfirmed(UserNotConfirmedException(UnsupportedSignInStepException(step)))

        AuthSignInStep.RESET_PASSWORD ->
            SignInResult.Failure(PasswordResetRequiredException(UnsupportedSignInStepException(step)))

        else -> SignInResult.Failure(UnsupportedSignInStepException(step))
    }

    private suspend fun signInOnce(email: String, password: String): SignInResult =
        suspendCancellableCoroutine { cont ->
            val options = AWSCognitoAuthSignInOptions.builder().authFlowType(AuthFlowType.USER_SRP_AUTH).build()
            auth.signIn(
                email,
                password,
                options,
                { result ->
                    val nextStep = result.nextStep
                    if (nextStep.signInStep != AuthSignInStep.DONE) {
                        log("Sign-in needs ${nextStep.signInStep}, additional info: ${nextStep.additionalInfo}")
                    }
                    cont.resume(signInResultFor(nextStep.signInStep, nextStep.toString()))
                },
                { error ->
                    cont.resume(
                        if (error is UserNotConfirmedException) {
                            SignInResult.UserNotConfirmed(error)
                        } else {
                            SignInResult.Failure(error)
                        }
                    )
                }
            )
        }

    override suspend fun resetPassword(email: String): AuthResult = call("Password reset OK") { onSuccess, onError ->
        auth.resetPassword(email, { onSuccess(it) }, onError)
    }

    override suspend fun confirmResetPassword(email: String, newPassword: String, code: String): AuthResult =
        call("New password confirmed") { onSuccess, onError ->
            auth.confirmResetPassword(email, newPassword, code, { onSuccess(null) }, onError)
        }

    /**
     * Signs out on the phone and asks Cognito to revoke the tokens. Only a failure to clear the
     * phone's session is a failure; if only the revoke fails, the phone is still signed out.
     */
    override suspend fun signOut(): AuthResult {
        // A sign-out is carried out even if its caller stops waiting: the participant asked for it.
        // The count goes up in the same step that takes the place in the queue, so a sign-in
        // either saw the old count and is queued before this (and gives up), or is queued after.
        return underSessionLock(skipIfAbandoned = false, reserve = { signOutGeneration.incrementAndGet() }) {
            signOutLocked()
        }
    }

    /**
     * Runs [block] in its turn in the session queue (see [sessionTail]), as a job of the app's scope that ends only when the
     * SDK calls in it have answered. A caller that times out or is cancelled only stops waiting:
     * the next operation waits until Amplify is done, so a sign-out or another sign-in never overlaps
     * a sign-in still running in the SDK. Amplify's own network timeouts bound how long that is.
     *
     * The place in the queue is taken when this is called, before anything is dispatched, so the
     * order cannot depend on which job the dispatcher runs first.
     *
     * With [skipIfAbandoned], a job whose caller stopped waiting before its turn does nothing when
     * its turn comes, so an abandoned sign-in never runs later with stale credentials. Once it has
     * started, it runs to the end. The caller's job is checked too: a cancelled caller is known at
     * once, while the flag is only set once its cancelled wait resumes, which can be after the
     * job's turn has come.
     */
    private suspend fun <R, T> underSessionLock(
        skipIfAbandoned: Boolean,
        reserve: () -> R,
        block: suspend (R) -> T
    ): T {
        val abandoned = AtomicBoolean(false)
        val callerJob = currentCoroutineContext()[Job]
        val job = synchronized(queueLock) {
            // [reserve] runs with the place in the queue taken, as one step (no suspension here).
            val reserved = reserve()
            afterReserve()
            val previous = sessionTail
            appScope.async(start = CoroutineStart.LAZY) {
                // Ends however the previous operation ended, failed or cancelled included.
                previous?.join()
                if (skipIfAbandoned && (abandoned.get() || callerJob?.isCancelled == true)) {
                    log("The caller stopped waiting before its turn in the session queue; skipping")
                    throw CancellationException("Abandoned before it started")
                }
                block(reserved)
            }.also {
                sessionTail = it
                it.start()
            }
        }
        try {
            return job.await()
        } catch (e: CancellationException) {
            abandoned.set(true)
            throw e
        }
    }

    private suspend fun signOutLocked(): AuthResult = when (val result = signOutResult()) {
        is AWSCognitoAuthSignOutResult.FailedSignOut -> AuthResult.Failure(result.exception)

        is AWSCognitoAuthSignOutResult.PartialSignOut -> {
            log("Signed out on the phone; Cognito did not confirm the token revoke")
            AuthResult.Success
        }

        else -> {
            log("Signed out")
            AuthResult.Success
        }
    }

    private suspend fun signOutResult(): AuthSignOutResult = suspendCancellableCoroutine { cont ->
        auth.signOut { cont.resume(it) }
    }

    /**
     * Runs one callback call and resumes with its outcome, logging [successLabel] with Amplify's
     * result on success.
     */
    private suspend fun call(
        successLabel: String,
        start: (onSuccess: (Any?) -> Unit, onError: (AuthException) -> Unit) -> Unit
    ): AuthResult = suspendCancellableCoroutine { cont ->
        start(
            { result ->
                log(if (result == null) successLabel else "$successLabel: $result")
                cont.resume(AuthResult.Success)
            },
            { error -> cont.resume(AuthResult.Failure(error)) }
        )
    }

    private fun log(message: String) = Timber.tag(TAG).d(message)

    private companion object {
        const val TAG = "AuthRepository"
    }
}

/**
 * A sign-in given up because the participant signed out while it waited. Not a rejection of the
 * credentials, so silent re-login reports Cognito as unavailable and no forced sign-out follows.
 */
class SignedOutWhileSigningInException :
    AuthException(
        "Signed out while the sign-in was waiting",
        "Sign in again"
    )
