package com.noel.minim

import android.accounts.Account
import android.accounts.AccountManager
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.util.Log
import java.io.IOException

/**
 * Sign-in with a Google account that is already on the phone: Android's account picker, then an
 * OAuth token for the YouTube scope from Google Play services. Google only hands that token to an
 * app registered as an Android OAuth client (package + signing-key SHA-1, here in the yt-dashboard
 * Cloud project, which has the YouTube Data API on). InnerTube takes it as "Authorization: Bearer"
 * in place of the cookies + SAPISIDHASH of the WebView sign-in, so there are no cookies to rotate.
 */
object PhoneAccount {
    const val TYPE = "com.google"
    private const val SCOPE = "oauth2:https://www.googleapis.com/auth/youtube"
    private const val TAG = "Minim"
    /** Google's access tokens last an hour; take a new one a bit before that */
    private const val TTL = 45 * 60 * 1000L

    @Volatile private var cached: String? = null
    @Volatile private var cachedAt = 0L

    /** The system account picker, showing only the Google accounts on the phone. */
    fun pickIntent(): Intent = AccountManager.newChooseAccountIntent(null, null, arrayOf(TYPE), null, null, null, null)

    /** Interactive: the first time Google shows its consent screen on top of [activity]. */
    fun request(activity: Activity, name: String, done: (Result<String>) -> Unit) {
        forget()
        AccountManager.get(activity).getAuthToken(Account(name, TYPE), SCOPE, null, activity, { f ->
            val r = runCatching { f.result.getString(AccountManager.KEY_AUTHTOKEN) ?: throw Exception("Google gave no token") }
            r.onSuccess { remember(it) }
            r.onFailure { Log.w(TAG, "phone account token: $it") }
            done(r)
        }, null)
    }

    /**
     * Blocking, never on the main thread. Null = Google wants the user again (consent withdrawn,
     * account removed); a network failure throws instead, so it can't be mistaken for a sign-out.
     */
    fun token(ctx: Context, name: String): String? {
        fresh()?.let { return it }
        synchronized(this) {
            fresh()?.let { return it }
            val t = try {
                AccountManager.get(ctx).blockingGetAuthToken(Account(name, TYPE), SCOPE, true)
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "phone account token: $e")
                throw IOException("Google account: ${e.message ?: e.javaClass.simpleName}")
            }
            if (t == null) Log.w(TAG, "phone account token: needs the user again")
            t?.let { remember(it) }
            return t
        }
    }

    /** The token was refused: drop it, so the next call gets a new one from Google. */
    fun invalidate(ctx: Context) {
        val t = cached ?: return
        cached = null
        AccountManager.get(ctx).invalidateAuthToken(TYPE, t)
    }

    fun forget() {
        cached = null
    }

    private fun fresh(): String? = cached?.takeIf { System.currentTimeMillis() - cachedAt < TTL }

    private fun remember(t: String) {
        cached = t
        cachedAt = System.currentTimeMillis()
    }
}
