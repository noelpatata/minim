package com.noel.minim.ui

import android.accounts.AccountManager
import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Bitmap
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.ui.text.font.FontWeight
import com.noel.minim.PhoneAccount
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
 * Sign-in: a Google account already on the phone first (account picker + Google's consent, no
 * password), the WebView login as the way in for any other account.
 */
@Composable
fun SignInScreen() {
    var web by remember { mutableStateOf<String?>(null) }
    web?.let { WebSignIn(it) } ?: PhoneSignIn(onLink = { web = it }, onPassword = { web = LOGIN })
}

@Composable
private fun SignInHeader(title: String) {
    Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { Ui.signInOpen = false }) { Icon(Icons.Rounded.Close, "Close", tint = C.text) }
        Text(title, color = C.text, fontSize = 17.sp)
    }
}

@Composable
private fun PhoneSignIn(onLink: (String) -> Unit, onPassword: () -> Unit) {
    val activity = LocalActivity.current
    var busy by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val name = res.data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME)
        if (res.resultCode != Activity.RESULT_OK || name == null || activity == null) return@rememberLauncherForActivityResult
        busy = "Asking Google for $name…"
        error = null
        PhoneAccount.webLogin(activity, name) { r ->
            busy = null
            r.onSuccess(onLink)
            r.onFailure { error = "Google said no: ${it.message ?: it.javaClass.simpleName}" }
        }
    }
    Column(Modifier.fillMaxSize().background(C.bg).statusBarsPadding().navigationBarsPadding()) {
        SignInHeader("Sign in to YouTube Music")
        Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Use an account on this phone", color = C.text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            Text("Pick one of the Google accounts already signed in on the phone. No password needed.", color = C.dim, fontSize = 14.sp)
            Spacer(Modifier.height(20.dp))
            Pill("Choose account", primary = true, icon = Icons.Rounded.AccountCircle) {
                if (busy == null) pick.launch(PhoneAccount.pickIntent())
            }
            Spacer(Modifier.height(12.dp))
            Pill("Sign in with a password instead", onClick = onPassword)
            Spacer(Modifier.height(20.dp))
            busy?.let { Text(it, color = C.dim, fontSize = 13.sp) }
            error?.let { Text(it, color = C.accent, fontSize = 13.sp) }
        }
    }
}

/**
 * Google sign-in in a WebView ([start] = the password login, or a one-time link for an account
 * on the phone). Once it lands on music.youtube.com with a session cookie, the
 * cookies and the WebView's own user agent become Minim's session (the PC version takes the
 * same pair from a Brave window) and the WebView is thrown away.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun WebSignIn(start: String) {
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
        SignInHeader("Sign in to YouTube Music")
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
                    loadUrl(start)
                }
            },
        )
    }
}
