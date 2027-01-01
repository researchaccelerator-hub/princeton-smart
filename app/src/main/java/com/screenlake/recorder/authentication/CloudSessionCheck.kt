package com.screenlake.recorder.authentication

import com.amplifyframework.core.Amplify
import javax.inject.Inject
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import timber.log.Timber

/**
 * Asks Amplify whether a participant is signed in now. Used to settle a sign-out that was
 * interrupted before its answer was known (see [com.screenlake.data.repository.AccountRepository.resolveSignOutPhase]).
 */
class CloudSessionCheck @Inject constructor() {

    /** true when signed in, false when signed out, null when it cannot tell (Amplify not set up, say). */
    suspend fun isSignedIn(): Boolean? = try {
        suspendCancellableCoroutine { cont ->
            Amplify.Auth.fetchAuthSession(
                { session -> if (cont.isActive) cont.resume(session.isSignedIn) },
                { error ->
                    Timber.w("Session check failed: %s", error.javaClass.simpleName)
                    if (cont.isActive) cont.resume(null)
                }
            )
        }
    } catch (e: IllegalStateException) {
        null
    }
}
