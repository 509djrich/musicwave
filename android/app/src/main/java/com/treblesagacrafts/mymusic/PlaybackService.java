package com.treblesagacrafts.mymusic;

import android.app.PendingIntent;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;

import androidx.annotation.Nullable;
import androidx.media3.common.AudioAttributes.Builder;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.session.MediaSession;
import androidx.media3.session.MediaSessionService;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Native playback engine (app v1.4). The WebView decks cannot be
 * trusted to auto-advance screen-off (Android freezes WebView JS and
 * may refuse play() on a paused spare deck), so the queue lives here
 * in ExoPlayer inside a MediaSessionService foreground service. The
 * site syncs a precomputed play-order queue (current + upcoming,
 * respecting queued/shuffle/repeat) over the JS bridge; ExoPlayer
 * advances through it with the screen off, and JS reconciles its UI
 * from state events / polling when it wakes.
 */
public class PlaybackService extends MediaSessionService {
    public interface StateListener { void onNativeState(String json); }
    private static volatile StateListener listener;
    public static void setStateListener(StateListener l) { listener = l; }

    public class LocalBinder extends Binder {
        public PlaybackService service() { return PlaybackService.this; }
    }
    private final IBinder binder = new LocalBinder();

    private ExoPlayer player;
    private MediaSession session;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private final Map<String, String> httpHeaders = new HashMap<>();
    private boolean duckEnabled = false;
    private float duckLevel = 0.2f;
    private float userVolume = 0.9f;
    private boolean duckingNow = false;
    private boolean resumeOnGain = false;
    private String lastError = null;

    private final AudioManager.OnAudioFocusChangeListener focusListener = change -> {
        if (player == null) return;
        switch (change) {
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                if (duckEnabled) {
                    duckingNow = true;
                    applyVolume();
                } else if (player.isPlaying()) {
                    resumeOnGain = true;
                    player.pause();
                }
                break;
            case AudioManager.AUDIOFOCUS_GAIN:
                duckingNow = false;
                applyVolume();
                if (resumeOnGain) { resumeOnGain = false; player.play(); }
                break;
            case AudioManager.AUDIOFOCUS_LOSS:
                duckingNow = false;
                resumeOnGain = false;
                applyVolume();
                player.pause();
                break;
        }
        emitState("focus");
    };

    @Override
    public void onCreate() {
        super.onCreate();
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        httpHeaders.put("User-Agent", "MyMusic-Android/1.4");
        DefaultHttpDataSource.Factory httpFactory = new DefaultHttpDataSource.Factory()
            .setUserAgent("MyMusic-Android/1.4")
            .setDefaultRequestProperties(httpHeaders)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15000)
            .setReadTimeoutMs(30000);
        player = new ExoPlayer.Builder(this)
            .setMediaSourceFactory(new DefaultMediaSourceFactory(httpFactory))
            // Focus is handled by our own listener so the duck toggle
            // (duck vs pause) is honoured exactly.
            .setAudioAttributes(new Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build(), false)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setHandleAudioBecomingNoisy(true)
            .build();
        player.setShuffleModeEnabled(false); // JS precomputes play order
        player.addListener(new Player.Listener() {
            @Override public void onMediaItemTransition(@Nullable MediaItem item, int reason) {
                lastError = null;
                emitState("transition");
            }
            @Override public void onIsPlayingChanged(boolean isPlaying) { emitState("playing"); }
            @Override public void onPlaybackStateChanged(int state) {
                if (state == Player.STATE_ENDED) emitState("ended");
                else emitState("state");
            }
            @Override public void onPlayerError(PlaybackException error) {
                // Never auto-skip a broken song: stay on it, report why.
                lastError = error.getErrorCodeName() + ": " + error.getMessage();
                emitState("error");
            }
            @Override public void onPositionDiscontinuity(Player.PositionInfo oldPos,
                    Player.PositionInfo newPos, int reason) { emitState("seek"); }
        });
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent sessionActivity = PendingIntent.getActivity(this, 0, open,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        session = new MediaSession.Builder(this, player)
            .setSessionActivity(sessionActivity)
            .build();
    }

    @Nullable
    @Override
    public MediaSession onGetSession(MediaSession.ControllerInfo controllerInfo) {
        return session;
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        if (MediaSessionService.SERVICE_INTERFACE.equals(intent.getAction())) {
            return super.onBind(intent);
        }
        return binder;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (player == null || !player.isPlaying()) stopSelf();
    }

    @Override
    public void onDestroy() {
        abandonFocus();
        if (session != null) { session.release(); session = null; }
        if (player != null) { player.release(); player = null; }
        super.onDestroy();
    }

    // ---- commands from the JS bridge (main thread) ----

    public void setQueue(String json) {
        try {
            JSONObject o = new JSONObject(json);
            String cookie = o.optString("cookie", "");
            if (!cookie.isEmpty()) httpHeaders.put("Cookie", cookie);
            String ua = o.optString("userAgent", "");
            if (!ua.isEmpty()) httpHeaders.put("User-Agent", ua);
            duckEnabled = o.optBoolean("duckEnabled", duckEnabled);
            duckLevel = (float) Math.max(0.05, Math.min(0.8, o.optDouble("duckLevel", duckLevel)));
            userVolume = (float) Math.max(0, Math.min(1, o.optDouble("volume", userVolume)));
            JSONArray items = o.optJSONArray("items");
            if (items == null || items.length() == 0) return;
            List<MediaItem> mediaItems = new ArrayList<>();
            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.getJSONObject(i);
                MediaMetadata.Builder meta = new MediaMetadata.Builder()
                    .setTitle(it.optString("title", ""))
                    .setArtist(it.optString("artist", ""))
                    .setAlbumTitle(it.optString("album", ""));
                String cover = it.optString("cover", "");
                if (!cover.isEmpty()) meta.setArtworkUri(Uri.parse(cover));
                mediaItems.add(new MediaItem.Builder()
                    .setMediaId(it.optLong("id", 0) + ":" + it.optInt("jsIndex", -1) + ":" + i)
                    .setUri(it.getString("url"))
                    .setMediaMetadata(meta.build())
                    .build());
            }
            int startIndex = Math.max(0, Math.min(mediaItems.size() - 1, o.optInt("startIndex", 0)));
            long startPosMs = Math.max(0, (long) (o.optDouble("position", 0) * 1000));
            int repeat = o.optInt("repeat", 0);
            player.setRepeatMode(repeat == 2 ? Player.REPEAT_MODE_ONE
                : repeat == 1 ? Player.REPEAT_MODE_ALL : Player.REPEAT_MODE_OFF);
            player.setPlaybackSpeed((float) Math.max(0.25, Math.min(3, o.optDouble("speed", 1))));
            applyVolume();
            lastError = null;
            player.setMediaItems(mediaItems, startIndex, startPosMs);
            player.prepare();
            if (o.optBoolean("autoplay", true)) {
                requestFocus();
                player.play();
            } else {
                player.pause();
            }
            emitState("queue");
        } catch (Exception e) {
            lastError = "queue: " + e.getMessage();
            emitState("error");
        }
    }

    public void play() { requestFocus(); if (player != null) player.play(); emitState("playing"); }
    public void pause() { resumeOnGain = false; if (player != null) player.pause(); emitState("playing"); }
    public void next() { if (player != null && player.hasNextMediaItem()) { requestFocus(); player.seekToNextMediaItem(); player.play(); } emitState("transition"); }
    public void previous() { if (player != null) { requestFocus(); player.seekToPreviousMediaItem(); player.play(); } emitState("transition"); }
    public void seekTo(long posMs) { if (player != null) player.seekTo(Math.max(0, posMs)); emitState("seek"); }
    public void stopPlayback() {
        resumeOnGain = false;
        if (player != null) { player.pause(); player.clearMediaItems(); }
        abandonFocus();
        emitState("stopped");
    }
    public void setVolume(float v) { userVolume = Math.max(0, Math.min(1, v)); applyVolume(); }
    public void setSpeed(float s) { if (player != null) player.setPlaybackSpeed(Math.max(0.25f, Math.min(3f, s))); }
    public void setRepeat(int repeat) {
        if (player != null) player.setRepeatMode(repeat == 2 ? Player.REPEAT_MODE_ONE
            : repeat == 1 ? Player.REPEAT_MODE_ALL : Player.REPEAT_MODE_OFF);
    }
    public void setDuck(boolean enabled, float level) {
        duckEnabled = enabled;
        duckLevel = Math.max(0.05f, Math.min(0.8f, level));
        if (!enabled) { duckingNow = false; applyVolume(); }
        if (player != null && player.isPlaying()) requestFocus();
    }

    public String stateJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("native", true);
            o.put("version", "1.4");
            if (player == null) { o.put("playing", false); return o.toString(); }
            MediaItem item = player.getCurrentMediaItem();
            long trackId = 0; int jsIndex = -1;
            if (item != null && item.mediaId != null) {
                String[] parts = item.mediaId.split(":");
                if (parts.length >= 2) {
                    try { trackId = Long.parseLong(parts[0]); jsIndex = Integer.parseInt(parts[1]); }
                    catch (NumberFormatException ignored) {}
                }
            }
            o.put("trackId", trackId);
            o.put("jsIndex", jsIndex);
            o.put("index", player.getCurrentMediaItemIndex());
            o.put("count", player.getMediaItemCount());
            o.put("position", player.getCurrentPosition() / 1000.0);
            long dur = player.getDuration();
            o.put("duration", dur == C.TIME_UNSET ? 0 : dur / 1000.0);
            o.put("playing", player.isPlaying());
            o.put("playWhenReady", player.getPlayWhenReady());
            o.put("ended", player.getPlaybackState() == Player.STATE_ENDED);
            o.put("buffering", player.getPlaybackState() == Player.STATE_BUFFERING);
            o.put("hasNext", player.hasNextMediaItem());
            o.put("ducking", duckingNow);
            if (lastError != null) o.put("error", lastError);
            return o.toString();
        } catch (Exception e) {
            return "{\"native\":true,\"playing\":false}";
        }
    }

    private void applyVolume() {
        if (player != null) player.setVolume(duckingNow ? userVolume * duckLevel : userVolume);
    }

    private void requestFocus() {
        if (audioManager == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setWillPauseWhenDucked(!duckEnabled)
                    .setOnAudioFocusChangeListener(focusListener)
                    .build();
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

    private void emitState(String event) {
        StateListener l = listener;
        if (l == null) return;
        try {
            JSONObject o = new JSONObject(stateJson());
            o.put("event", event);
            l.onNativeState(o.toString());
        } catch (Exception ignored) {}
    }
}
