package com.treblesagacrafts.mymusic;

import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import androidx.activity.EdgeToEdge;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);
        // v1.1 background audio: allow the WebView to start/resume media
        // without a fresh tap (Connect transfer, lock-screen play,
        // next-track auto-advance with the screen off).
        try {
            getBridge().getWebView().getSettings()
                .setMediaPlaybackRequiresUserGesture(false);
                getBridge().getWebView().setOffscreenPreRaster(true); // v1.2 keep media pipeline warm screen-off
        } catch (Exception ignored) {}
        // Android 13+: the mediaPlayback foreground-service notification
        // (lock-screen controls) needs POST_NOTIFICATIONS granted.
        if (Build.VERSION.SDK_INT >= 33
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(
                this, new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1001);
        }
    }
}
