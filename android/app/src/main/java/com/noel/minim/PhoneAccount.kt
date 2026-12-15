package com.noel.minim

import android.accounts.AccountManager
import android.content.Intent
import java.net.URLEncoder

/**
 * "Choose account": Android's account picker for the Google accounts on the phone, then Google's
 * own sign-in page with that email already filled in, so Google goes straight to its check (the
 * password, a "Tap Yes" prompt or a passkey, whatever the account uses).
 *
 * A full no-password sign-in from the phone's stored login is not possible for an app that isn't
 * Google's (tried 15-12-2026): an OAuth token from Play services gets HTTP 400 from YouTube Music's
 * web API on every request, and a "weblogin:" one-time link lands on a blank Google sign-in page.
 */
object PhoneAccount {
    private const val TYPE = "com.google"
    private const val CONTINUE = "https://music.youtube.com"

    /** The system account picker, showing only the Google accounts on the phone. */
    fun pickIntent(): Intent = AccountManager.newChooseAccountIntent(null, null, arrayOf(TYPE), null, null, null, null)

    /** Google's sign-in page for [email], ending on music.youtube.com; null = an empty login form. */
    fun loginUrl(email: String? = null): String =
        "https://accounts.google.com/ServiceLogin?continue=" + enc(CONTINUE) +
            (email?.let { "&Email=" + enc(it) } ?: "")

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
}
