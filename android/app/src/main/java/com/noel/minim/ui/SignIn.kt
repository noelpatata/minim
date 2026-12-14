package com.noel.minim.ui

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView

private const val LOGIN = "https://accounts.google.com/ServiceLogin?continue=https%3A%2F%2Fmusic.youtube.com"

/**
 * Google sign-in in a WebView. Once it lands on music.youtube.com with a session cookie, the
 * cookies and the WebView's own user agent become Minim's session (the PC version takes the
 * same pair from a Brave window) and the WebView is thrown away.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun SignInScreen() {
    var loading by remember { mutableStateOf(true) }
    var web by remember { mutableStateOf<WebView?>(null) }
    var done by remember { mutableStateOf(false) }
    DisposableEffect(Unit) {
        onDispose {
            web?.apply {
                stopLoading()
                destroy()
            }
        }
    }
    Column(Modifier.fillMaxSize().background(C.bg).statusBarsPadding().navigationBarsPadding()) {
        Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { Ui.signInOpen = false }) { Icon(Icons.Rounded.Close, "Close", tint = C.text) }
            Text("Sign in to YouTube Music", color = C.text, fontSize = 17.sp)
        }
        Box(Modifier.fillMaxWidth().height(2.dp)) { if (loading) LinearProgressIndicator(color = C.accent, modifier = Modifier.fillMaxWidth()) }
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                CookieManager.getInstance().setAcceptCookie(true)
                WebView(ctx).apply {
                    web = this
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.userAgentString = WebSettings.getDefaultUserAgent(ctx)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                    webViewClient = object : WebViewClient() {
                        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                            loading = true
                        }

                        override fun onPageFinished(view: WebView, url: String?) {
                            loading = false
                            val u = url?.let { Uri.parse(it) } ?: return
                            if (done || u.scheme != "https" || u.host != "music.youtube.com") return
                            val cookie = CookieManager.getInstance().getCookie("https://music.youtube.com") ?: return
                            if (!cookie.contains("__Secure-3PAPISID=")) return
                            done = true
                            val ua = view.settings.userAgentString
                            view.stopLoading()
                            Ui.signedInWith(cookie, ua)
                        }
                    }
                    loadUrl(LOGIN)
                }
            },
        )
    }
}
