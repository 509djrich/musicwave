package com.treblesagacrafts.mymusic;

import android.Manifest;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.webkit.CookieManager;
import android.view.KeyEvent;
import android.webkit.JavascriptInterface;
import android.widget.Toast;
import androidx.activity.EdgeToEdge;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import com.getcapacitor.BridgeActivity;

import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.Queue;

/**
 * App v1.5: JS bridge to the native ExoPlayer PlaybackService.
 * Screen-off auto-advance is owned by the service; this activity only
 * forwards queue/controls and relays state events back into the page.
 * The old WebView duck bridge remains as the fallback player path.
 */
public class MainActivity extends BridgeActivity {
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private volatile boolean duckEnabled = false;
    private volatile float duckLevel = 0.2f;

    // Hardware volume keys -> remote Connect player (Spotify Connect
    // behaviour). Site JS publishes state via setRemoteVolumeState();
    // while active, volume keys step the REMOTE volume and are
    // consumed so phone media volume does not change.
    private volatile boolean remoteVolumeActive = false;
    private volatile float remoteVolume = 0.9f;
    private volatile String remoteVolumeName = "";
    private Toast volumeToast;
    private long volumeToastAt = 0;

    private PlaybackService playback;
    private boolean bindRequested = false;
    private final Queue<Runnable> pendingCommands = new ArrayDeque<>();

    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder service) {
            playback = ((PlaybackService.LocalBinder) service).service();
            playback.setDuck(duckEnabled, duckLevel);
            Runnable r;
            while ((r = pendingCommands.poll()) != null) r.run();
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            playback = null;
            bindRequested = false;
        }
    };

    private void ensureService() {
        if (playback != null || bindRequested) return;
        bindRequested = true;
        Intent intent = new Intent(this, PlaybackService.class);
        // Started (not just bound) so playback survives the activity /
        // WebView being frozen or killed screen-off. The service
        // promotes itself to foreground via MediaSessionService when
        // playing; we start it while the app is in the foreground.
        try { startService(intent); } catch (Exception ignored) {}
        try { bindService(intent, connection, Context.BIND_AUTO_CREATE); }
        catch (Exception e) { bindRequested = false; }
    }

    private void withService(Runnable command) {
        runOnUiThread(() -> {
            ensureService();
            if (playback != null) command.run();
            else pendingCommands.add(command);
        });
    }

    // ---- WebView fallback duck (v1.3 behaviour, unchanged) ----
    private final AudioManager.OnAudioFocusChangeListener focusListener = change -> {
        if (!duckEnabled || playback != null) return; // native service owns focus
        String ev = null;
        if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) ev = "duck";
        else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) ev = "loss_transient";
        else if (change == AudioManager.AUDIOFOCUS_GAIN) ev = "gain";
        if (ev != null) notifyJs(ev);
    };

    private void notifyJs(String ev) {
        runOnUiThread(() -> {
            try {
                getBridge().getWebView().evaluateJavascript(
                    "window.MyMusicAudioFocusNative&&MyMusicAudioFocusNative('" + ev + "')", null);
            } catch (Exception ignored) {}
        });
    }

    private void requestFocus() {
        if (audioManager == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                if (focusRequest == null) {
                    focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                        .setWillPauseWhenDucked(false)
                        .setOnAudioFocusChangeListener(focusListener)
                        .build();
                }
                audioManager.requestAudioFocus(focusRequest);
            } else {
                audioManager.requestAudioFocus(focusListener,
                    AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
            }
        } catch (Exception ignored) {}
    }

    private void abandonFocus() {
        if (audioManager == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 26 && focusRequest != null)
                audioManager.abandonAudioFocusRequest(focusRequest);
            else
                audioManager.abandonAudioFocus(focusListener);
        } catch (Exception ignored) {}
    }

    public class NativeBridge {
        @JavascriptInterface
        public String nativePing() { return "1.6"; }

        @JavascriptInterface
        public void setRemoteVolumeState(boolean active, float volume, String name) {
            remoteVolumeActive = active;
            remoteVolume = Math.max(0f, Math.min(1f, volume));
            remoteVolumeName = name != null ? name : "";
        }

        @JavascriptInterface
        public void setDuckEnabled(boolean enabled) {
            duckEnabled = enabled;
            if (playback != null) playback.setDuck(enabled, duckLevel);
            if (enabled) requestFocus(); else { abandonFocus(); notifyJs("gain"); }
        }

        @JavascriptInterface
        public void setDuckLevel(float level) {
            duckLevel = Math.max(0.05f, Math.min(0.8f, level));
            if (playback != null) playback.setDuck(duckEnabled, duckLevel);
        }

        @JavascriptInterface
        public boolean nativePlayQueue(String json) {
            try {
                JSONObject o = new JSONObject(json);
                // Stream auth: hand ExoPlayer the WebView session cookies
                // for the site origin (stream.php requires login).
                String origin = o.optString("origin", "https://musicwave.treblesagacrafts.com");
                String cookie = CookieManager.getInstance().getCookie(origin);
                if (cookie != null && !cookie.isEmpty()) o.put("cookie", cookie);
                try {
                    String ua = getBridge().getWebView().getSettings().getUserAgentString();
                    if (ua != null) o.put("userAgent", ua);
                } catch (Exception ignored) {}
                final String payload = o.toString();
                withService(() -> playback.setQueue(payload));
                return true;
            } catch (Exception e) {
                return false; // JS falls back to WebView decks
            }
        }

        @JavascriptInterface public void nativeSetConnect(String json){try{JSONObject o=new JSONObject(json);String c=CookieManager.getInstance().getCookie(o.optString("origin","https://musicwave.treblesagacrafts.com"));withService(()->playback.setConnectTemplate(json,c));}catch(Exception ignored){}}
        @JavascriptInterface public void nativePlay() { withService(() -> playback.play()); }
        @JavascriptInterface public void nativePause() { withService(() -> playback.pause()); }
        @JavascriptInterface public void nativeNext() { withService(() -> playback.next()); }
        @JavascriptInterface public void nativePrev() { withService(() -> playback.previous()); }
        @JavascriptInterface public void nativeSeek(double seconds) {
            withService(() -> playback.seekTo((long) (seconds * 1000)));
        }
        @JavascriptInterface public void nativeStop() { withService(() -> playback.stopPlayback()); }
        @JavascriptInterface public void nativeSetVolume(float v) {
            withService(() -> playback.setVolume(v));
        }
        @JavascriptInterface public void nativeSetSpeed(float s) {
            withService(() -> playback.setSpeed(s));
        }
        @JavascriptInterface public void nativeSetRepeat(int repeat) {
            withService(() -> playback.setRepeat(repeat));
        }

        @JavascriptInterface
        public String nativeGetState() {
            PlaybackService p = playback;
            if (p == null) return "{\"native\":true,\"version\":\"1.4\",\"playing\":false,\"bound\":false}";
            return p.stateJson();
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        PlaybackService.setStateListener(json -> runOnUiThread(() -> {
            try {
                getBridge().getWebView().evaluateJavascript(
                    "window.MyMusicNativeEvent&&MyMusicNativeEvent(" + JSONObject.quote(json) + ")", null);
            } catch (Exception ignored) {}
        }));
        try {
            getBridge().getWebView().getSettings()
                .setMediaPlaybackRequiresUserGesture(false);
            getBridge().getWebView().addJavascriptInterface(new NativeBridge(), "MyMusicNative");
        } catch (Exception ignored) {}
        if (Build.VERSION.SDK_INT >= 33
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(
                this, new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1001);
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        if ((code == KeyEvent.KEYCODE_VOLUME_UP
                || code == KeyEvent.KEYCODE_VOLUME_DOWN)
                && remoteVolumeActive) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                float step = (code == KeyEvent.KEYCODE_VOLUME_UP ? 1f : -1f) / 15f;
                remoteVolume = Math.max(0f, Math.min(1f, remoteVolume + step));
                final String js = "window.__mmStepRemoteVolume&&"
                    + "__mmStepRemoteVolume(" + step + ")";
                try {
                    getBridge().getWebView().evaluateJavascript(js, null);
                } catch (Exception ignored) {}
                showRemoteVolumeToast();
            }
            return true; // consume DOWN and UP: no phone volume change
        }
        return super.dispatchKeyEvent(event);
    }

    private void showRemoteVolumeToast() {
        long now = System.currentTimeMillis();
        if (now - volumeToastAt < 400 && volumeToast != null) {
            // Reuse the visible toast, just update its text.
        } else {
            volumeToastAt = now;
        }
        String label = (remoteVolumeName.isEmpty() ? "computer" : remoteVolumeName)
            + " volume " + Math.round(remoteVolume * 100) + "%";
        if (volumeToast == null) {
            volumeToast = Toast.makeText(this, label, Toast.LENGTH_SHORT);
        } else {
            volumeToast.setText(label);
        }
        volumeToast.show();
    }

    @Override
    public void onResume() {
        super.onResume();
        if (duckEnabled && playback == null) requestFocus();
        // Rebind to a still-playing service (activity recreated) and
        // re-emit state so the page icon/progress reconcile at once.
        ensureService();
        if (playback != null) playback.emitCurrentState();
    }

    @Override
    public void onDestroy() {
        // Richard rule: closing app stops music. Screen-off keeps playing
        // (activity not destroyed then); swipe-close/finish stops service.
        if (isFinishing() && playback != null) playback.stopPlayback();
        try { if (bindRequested) unbindService(connection); } catch (Exception ignored) {}
        super.onDestroy();
    }
}
