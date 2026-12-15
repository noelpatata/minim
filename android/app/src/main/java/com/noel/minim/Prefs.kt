package com.noel.minim

import android.content.Context

/** Everything Minim keeps between runs: the YouTube session and a few player switches. */
class Prefs(ctx: Context) {
    private val p = ctx.getSharedPreferences("minim", Context.MODE_PRIVATE)

    /** music.youtube.com cookie header, as taken from the sign-in WebView (and rotated since). */
    var cookie: String?
        get() = p.getString("cookie", null)
        set(v) = p.edit().putString("cookie", v).apply()

    /** the user agent of the WebView that signed in: the session is only ever replayed with it */
    var ua: String?
        get() = p.getString("ua", null)
        set(v) = p.edit().putString("ua", v).apply()

    /** Google account on the phone Minim signed in with (OAuth via Play services); null = WebView cookies or signed out */
    var phoneAccount: String?
        get() = p.getString("phone_account", null)
        set(v) = p.edit().putString("phone_account", v).apply()

    /** brand channel pageId (X-Goog-PageId / onBehalfOfUser); null = the main channel */
    var pageId: String?
        get() = p.getString("page_id", null)
        set(v) = p.edit().putString("page_id", v).apply()

    var account: String?
        get() = p.getString("account", null)
        set(v) = p.edit().putString("account", v).apply()

    var autoplay: Boolean
        get() = p.getBoolean("autoplay", true)
        set(v) = p.edit().putBoolean("autoplay", v).apply()

    var shuffle: Boolean
        get() = p.getBoolean("shuffle", false)
        set(v) = p.edit().putBoolean("shuffle", v).apply()

    /** Player.REPEAT_MODE_* */
    var repeat: Int
        get() = p.getInt("repeat", 0)
        set(v) = p.edit().putInt("repeat", v).apply()

    fun signOut() {
        p.edit().remove("cookie").remove("ua").remove("page_id").remove("account").remove("phone_account").apply()
    }
}
