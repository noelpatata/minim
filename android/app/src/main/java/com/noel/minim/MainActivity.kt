package com.noel.minim

import android.content.ComponentName
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.content.ContextCompat
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.noel.minim.ui.AppRoot
import com.noel.minim.ui.Ui

class MainActivity : ComponentActivity() {
    private var future: ListenableFuture<MediaController>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(0), navigationBarStyle = SystemBarStyle.dark(0))
        super.onCreate(savedInstanceState)
        Ui.init()
        setContent { AppRoot() }
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val f = MediaController.Builder(this, token).buildAsync()
        future = f
        f.addListener({ runCatching { Ui.attach(f.get()) } }, ContextCompat.getMainExecutor(this))
    }

    override fun onDestroy() {
        Ui.detach()
        future?.let { MediaController.releaseFuture(it) }
        super.onDestroy()
    }
}
