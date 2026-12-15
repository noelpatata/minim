package com.noel.minim

import android.accounts.Account
import android.accounts.AccountManager
import android.app.Activity
import android.content.Intent
import android.util.Log
import java.net.URLEncoder

/**
 * Sign-in with a Google account that is already on the phone: Android's account picker, then a
 * one-time web sign-in link for that account from Google Play services ("weblogin:" token). The
 * sign-in WebView opens the link and ends on music.youtube.com with the same cookies a password
 * sign-in gives, so the rest of Minim works as before. (OAuth tokens are no use here: YouTube
 * Music's web API answers 400 to a Bearer token from any app but Google's own.)
 */
object PhoneAccount {
    const val TYPE = "com.google"
    private const val TAG = "Minim"
    private val WEBLOGIN = "weblogin:service=youtube&continue=" + URLEncoder.encode("https://music.youtube.com/", "UTF-8")

    /** The system account picker, showing only the Google accounts on the phone. */
    fun pickIntent(): Intent = AccountManager.newChooseAccountIntent(null, null, arrayOf(TYPE), null, null, null, null)

    /** Interactive (Google may ask the user to allow it on top of [activity]); gives the link to open. */
    fun webLogin(activity: Activity, name: String, done: (Result<String>) -> Unit) {
        val am = AccountManager.get(activity)
        am.getAuthToken(Account(name, TYPE), WEBLOGIN, null, activity, { f ->
            val r = runCatching {
                val url = f.result.getString(AccountManager.KEY_AUTHTOKEN) ?: throw Exception("Google gave no link")
                // single use: drop it from Google's cache so the next sign-in gets a fresh one
                am.invalidateAuthToken(TYPE, url)
                if (!url.startsWith("https://")) throw Exception("unexpected answer from Google")
                url
            }
            r.onFailure { Log.w(TAG, "phone account weblogin: $it") }
            done(r)
        }, null)
    }
}
