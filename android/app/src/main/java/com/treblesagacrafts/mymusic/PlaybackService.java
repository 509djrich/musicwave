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
import androidx.media3.session.DefaultMediaNotificationProvider;
import androidx.media3.session.MediaSessionService;

import org.json.JSONArray;
import org.json.JSONObject;

import android.os.Handler;
import android.os.Looper;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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
    // v1.5 Connect heartbeat: JS is frozen screen-off, so the service
    // itself publishes native state (and picks up simple commands)
    // every 10s while playing. Template supplied by JS in setQueue.
    private JSONObject connectTemplate = null;
    private String connectCookie = "";
    private long connectSeq = 0;
    private String pendingAckId = "";
    private final Map<String, byte[]> artworkCache = new HashMap<>();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService netExec = Executors.newSingleThreadExecutor();
    private final Runnable connectBeat = new Runnable() {
        @Override public void run() {
            publishConnectState();
            mainHandler.postDelayed(this, 5000); // always: PC cast commands land paused/background
        }
    };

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
        httpHeaders.put("User-Agent", "MyMusic-Android/1.5");
        DefaultHttpDataSource.Factory httpFactory = new DefaultHttpDataSource.Factory()
            .setUserAgent("MyMusic-Android/1.5")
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
                fetchArtworkForCurrent();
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
        // Explicit Media3 notification (title/artist/art/controls/
        // progress on lock screen). The Capgo plugin's always-on
        // generic "MyMusic is running" service is disabled in
        // capacitor.config (duringPlayback) so it cannot shadow this.
        DefaultMediaNotificationProvider notificationProvider =
            new DefaultMediaNotificationProvider.Builder(this)
                .setChannelId("mymusic_playback")
                .build();
        setMediaNotificationProvider(notificationProvider);
        session = new MediaSession.Builder(this, player)
            .setSessionActivity(sessionActivity)
            .build();
        addSession(session); // required: publishes lock-screen/notification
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
        mainHandler.removeCallbacks(connectBeat);
        netExec.shutdownNow();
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
            if (!cookie.isEmpty()) { httpHeaders.put("Cookie", cookie); connectCookie = cookie; }
            JSONObject ct = o.optJSONObject("connect");
            if (ct != null) {
                connectTemplate = ct;
                JSONObject cst = ct.optJSONObject("state");
                if (cst != null) connectSeq = Math.max(connectSeq, cst.optLong("state_seq", 0));
            }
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
                String title = it.optString("title", "");
                String artist = it.optString("artist", "");
                String album = it.optString("album", "");
                MediaMetadata.Builder meta = new MediaMetadata.Builder()
                    .setTitle(title)
                    .setDisplayTitle(title)
                    .setArtist(artist)
                    .setSubtitle(artist)
                    .setAlbumTitle(album)
                    .setDescription(album)
                    .setIsPlayable(true);
                long durMs = (long) (it.optDouble("duration", 0) * 1000);
                if (durMs > 0) meta.setDurationMs(durMs);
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
            scheduleConnectBeat(300);
            fetchArtworkForCurrent();
        } catch (Exception e) {
            lastError = "queue: " + e.getMessage();
            emitState("error");
        }
    }

    public void setConnectTemplate(String json,String cookie){try{connectTemplate=new JSONObject(json);if(cookie!=null&&!cookie.isEmpty())connectCookie=cookie;scheduleConnectBeat(100);}catch(Exception ignored){}}
    public void play() { requestFocus(); if (player != null) player.play(); emitState("playing");  scheduleConnectBeat(300); }
    public void pause() { resumeOnGain = false; if (player != null) player.pause(); emitState("playing");  scheduleConnectBeat(300); }
    public void next() { if (player != null && player.hasNextMediaItem()) { requestFocus(); player.seekToNextMediaItem(); player.play(); } emitState("transition"); }
    public void previous() { if (player != null) { requestFocus(); player.seekToPreviousMediaItem(); player.play(); } emitState("transition"); }
    public void seekTo(long posMs) { if (player != null) player.seekTo(Math.max(0, posMs)); emitState("seek"); }
    public void stopPlayback() {
        resumeOnGain = false;
        if (player != null) { player.pause(); player.clearMediaItems(); }
        abandonFocus();
        emitState("stopped");
        publishConnectState();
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
            o.put("version", "1.5");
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

    private void fetchArtworkForCurrent() {
        // Cover URLs need the login cookie; the system artwork loader
        // has none, so lock-screen art stayed blank. Fetch bytes here
        // (with cookie) and embed as artworkData on the current item.
        if (player == null) return;
        MediaItem item = player.getCurrentMediaItem();
        if (item == null || item.mediaMetadata == null
                || item.mediaMetadata.artworkUri == null
                || item.mediaMetadata.artworkData != null) return;
        final String url = item.mediaMetadata.artworkUri.toString();
        final int index = player.getCurrentMediaItemIndex();
        final String mediaId = item.mediaId;
        byte[] cached = artworkCache.get(url);
        if (cached != null) { applyArtwork(index, mediaId, cached); return; }
        final String cookie = connectCookie;
        netExec.execute(() -> {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(15000);
                if (!cookie.isEmpty()) conn.setRequestProperty("Cookie", cookie);
                conn.setRequestProperty("User-Agent", "MyMusic-Android/1.5");
                if (conn.getResponseCode() < 200 || conn.getResponseCode() >= 300) return;
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                try (InputStream in = conn.getInputStream()) {
                    byte[] buf = new byte[16384]; int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        if (out.size() > 2_000_000) return; // sanity cap
                    }
                }
                byte[] bytes = out.toByteArray();
                if (bytes.length == 0) return;
                mainHandler.post(() -> {
                    artworkCache.put(url, bytes);
                    if (artworkCache.size() > 12) artworkCache.clear();
                    applyArtwork(index, mediaId, bytes);
                });
            } catch (Exception ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }

    private void applyArtwork(int index, String mediaId, byte[] bytes) {
        if (player == null || index < 0 || index >= player.getMediaItemCount()) return;
        MediaItem cur = player.getMediaItemAt(index);
        if (cur == null || (mediaId != null && !mediaId.equals(cur.mediaId))) return;
        if (cur.mediaMetadata != null && cur.mediaMetadata.artworkData != null) return;
        MediaMetadata meta = (cur.mediaMetadata == null
                ? new MediaMetadata.Builder()
                : cur.mediaMetadata.buildUpon())
            .setArtworkData(bytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            .build();
        player.replaceMediaItem(index, cur.buildUpon().setMediaMetadata(meta).build());
    }

    private void scheduleConnectBeat(long delayMs) {
        mainHandler.removeCallbacks(connectBeat);
        mainHandler.postDelayed(connectBeat, delayMs);
    }

    private void publishConnectState() {
        final JSONObject tpl = connectTemplate;
        if (tpl == null || player == null) return;
        final String stateJson;
        try {
            JSONObject base = tpl.optJSONObject("state");
            if (base == null) return;
            JSONObject st = new JSONObject(base.toString());
            JSONObject cur = new JSONObject(stateJson());
            long now = System.currentTimeMillis();
            st.put("qIndex", cur.optInt("jsIndex", st.optInt("qIndex", 0)));
            st.put("track_id", cur.optLong("trackId", 0));
            st.put("position", cur.optDouble("position", 0));
            st.put("duration", cur.optDouble("duration", st.optDouble("duration", 0)));
            boolean playing = cur.optBoolean("playing", false) || cur.optBoolean("playWhenReady", false);
            if (cur.optBoolean("ended", false)) playing = false;
            st.put("playing", playing);
            st.put("native", true);
            st.put("visible", false);
            st.put("mirroring", false);
            st.put("heartbeat_at", now);
            st.put("updated_at", now);
            st.put("state_seq", ++connectSeq);
            if (st.optLong("claim_at", 0) == 0 && playing) st.put("claim_at", now);
            // Title/artist from current media metadata.
            MediaItem item = player.getCurrentMediaItem();
            if (item != null && item.mediaMetadata != null) {
                if (item.mediaMetadata.title != null) st.put("title", item.mediaMetadata.title.toString());
                if (item.mediaMetadata.artist != null) st.put("artist", item.mediaMetadata.artist.toString());
            }
            stateJson = st.toString();
        } catch (Exception e) { return; }
        final String endpoint = tpl.optString("endpoint", "");
        if (endpoint.isEmpty()) return;
        final String csrf = tpl.optString("csrf", "");
        final String deviceKey = tpl.optString("device_key", "");
        final String deviceName = tpl.optString("device_name", "Android phone");
        final String deviceType = tpl.optString("device_type", "phone");
        final String platform = tpl.optString("platform", "Android");
        final String cookie = connectCookie;
        final String ack = pendingAckId; pendingAckId = "";
        netExec.execute(() -> {
            HttpURLConnection conn = null;
            try {
                StringBuilder body = new StringBuilder();
                appendForm(body, "csrf", csrf);
                appendForm(body, "device_key", deviceKey);
                appendForm(body, "device_name", deviceName);
                appendForm(body, "device_type", deviceType);
                appendForm(body, "platform", platform);
                appendForm(body, "wait", "0");
                if (!ack.isEmpty()) appendForm(body, "ack_command_id", ack);
                appendForm(body, "state", stateJson);
                conn = (HttpURLConnection) new URL(endpoint).openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(15000);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
                if (!cookie.isEmpty()) conn.setRequestProperty("Cookie", cookie);
                conn.setRequestProperty("User-Agent", "MyMusic-Android/1.5");
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) { os.write(bytes); }
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) return;
                StringBuilder resp = new StringBuilder();
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line; while ((line = br.readLine()) != null) resp.append(line);
                }
                JSONObject d = new JSONObject(resp.toString());
                JSONArray cmds = d.optJSONArray("commands");
                if (cmds != null && cmds.length() > 0) {
                    mainHandler.post(() -> applyConnectCommands(cmds));
                }
            } catch (Exception ignored) {
                // Best-effort: next beat / JS wake republishes.
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }

    private static void appendForm(StringBuilder body, String key, String value) throws Exception {
        if (body.length() > 0) body.append('&');
        body.append(URLEncoder.encode(key, "UTF-8")).append('=')
            .append(URLEncoder.encode(value == null ? "" : value, "UTF-8"));
    }

    private void applyConnectCommands(JSONArray cmds) {
        // Simple transport commands land natively screen-off.
        // transfer/play_queue need JS queue resolution: leave them
        // for JS on wake (do not ack those here).
        for (int i = 0; i < cmds.length(); i++) {
            JSONObject cmd = cmds.optJSONObject(i);
            if (cmd == null) continue;
            String type = cmd.optString("type", "");
            JSONObject p = cmd.optJSONObject("payload");
            boolean handled = true;
            switch (type) {
                case "play": play(); break;
                case "pause": pause(); break;
                case "toggle":
                    if (player != null && (player.isPlaying() || player.getPlayWhenReady())) pause();
                    else play();
                    break;
                case "next": next(); break;
                case "prev": previous(); break;
                case "seek": seekTo((long) ((p == null ? 0 : p.optDouble("position", 0)) * 1000)); break;
                case "volume": setVolume((float) (p == null ? userVolume : p.optDouble("volume", userVolume))); break;
                case "shuffle": case "repeat":
                    // Play order is JS-precomputed; JS applies on wake.
                    handled = false; break;
                case "transfer": case "play_queue": {
                    JSONObject st=p==null?null:p.optJSONObject("state");
                    JSONArray q=st==null?null:st.optJSONArray("queue");
                    if(q==null||q.length()==0){handled=false;break;}
                    try{
                      JSONObject tpl=connectTemplate;String ep=tpl==null?"":tpl.optString("endpoint","");
                      String base=ep.replaceAll("api\\.php.*$","");
                      JSONObject payload=new JSONObject();JSONArray items=new JSONArray();
                      int qi=Math.max(0,Math.min(q.length()-1,st.optInt("qIndex",0)));
                      JSONArray durs=st.optJSONArray("queue_durations");
                      for(int j=qi;j<Math.min(q.length(),qi+100);j++){
                        JSONObject it=new JSONObject();long id=q.optLong(j);
                        it.put("id",id);it.put("jsIndex",j);it.put("url",base+"stream.php?id="+id);
                        it.put("title",j==qi?st.optString("title",""):"");it.put("artist",j==qi?st.optString("artist",""):"");
                        it.put("duration",durs==null?0:durs.optDouble(j,0));items.put(it);
                      }
                      payload.put("items",items);payload.put("startIndex",0);
                      payload.put("position",st.optDouble("position",0));payload.put("autoplay",true);
                      payload.put("repeat",st.optInt("repeat",0));payload.put("volume",st.optDouble("volume",userVolume));
                      if(tpl!=null){JSONObject ns=new JSONObject(st.toString());ns.put("native",true);ns.put("playing",true);tpl.put("state",ns);payload.put("connect",tpl);}
                      setQueue(payload.toString());
                    }catch(Exception e){handled=false;}
                    break;
                }
                default: handled = false; break;
            }
            if (handled) pendingAckId = String.valueOf(cmd.optLong("id", 0));
        }
        scheduleConnectBeat(300);
    }

    public void emitCurrentState() { emitState("resume"); scheduleConnectBeat(100); }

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
