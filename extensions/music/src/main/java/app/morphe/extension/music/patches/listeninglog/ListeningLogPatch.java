/*
 * Copyright 2026 nullrender.
 * Part of an unofficial fork of MorpheApp/morphe-patches.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches.listeninglog;

import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaRouter;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Process;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import app.morphe.extension.music.shared.VideoInformation;
import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;

/**
 * Appends one JSON object per line for every event, so the raw history can be re-analysed
 * later with different rules. Writes happen on a single background thread.
 */
@SuppressWarnings("unused")
public final class ListeningLogPatch {
    // 2: adds the "start" event, because "request" fires when the next track is preloaded,
    //    and the "actions" and "error" fields to "state".
    // 3: adds the "session" event (device, profile, app version) at the top of every file and
    //    app process, the
    //    "end" event (time really played, last position, whether the track reached its end),
    //    "output", "outputName" and "volumePct" to "start", a new "start" when a track is
    //    played again from the beginning, and logs "error" only when it changes.
    private static final int SCHEMA_VERSION = 3;
    private static final String FOLDER = "listening-log";
    private static final ExecutorService WRITER = Executors.newSingleThreadExecutor();

    /**
     * A position jump larger than this between two time updates (about a second apart) is a
     * seek, not playback. Leaves room for 2x speed and late updates.
     */
    private static final long MAX_TICK_MS = 5000;
    /** A track counts as played to its end when it stopped this close to its duration. */
    private static final long END_MARGIN_MS = 3000;
    /** Position a replay restarts from; the end it replays from must be within this of the end. */
    private static final long REPLAY_WINDOW_MS = 5000;

    // Dedup state of the hooks. Reset when a new file starts, so its first lines are complete.
    private static String lastMetadataKey;
    private static int lastState = Integer.MIN_VALUE;
    private static long lastPosition = Long.MIN_VALUE;
    private static float lastSpeed = Float.NaN;
    private static String lastActions;
    private static String lastPlaylistKey;
    private static String lastError = "";
    /** Set by the writer thread when it opens a new file; read by the hooks. */
    private static volatile boolean newFileStarted;

    // The track playing now, for its "end" event.
    private static String currentVideoId;
    private static long currentDurationMs;
    private static long playedMs;
    private static long lastTickPositionMs = -1;
    /** Wall-clock time of the last update in which the position moved forward. */
    private static long lastPlayedTime;

    /** Touched only on the writer thread. */
    private static String currentFileName;

    private ListeningLogPatch() {
    }

    public static synchronized void onSetMetadata(MediaMetadata metadata) {
        try {
            if (metadata == null) return;
            resetDedupIfNewFile();
            String title = metadata.getString(MediaMetadata.METADATA_KEY_TITLE);
            String artist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST);
            String album = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM);
            String mediaId = metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID);
            long durationMs = metadata.getLong(MediaMetadata.METADATA_KEY_DURATION);

            // The app republishes the same metadata many times; keep only real changes.
            String key = title + '\u0000' + artist + '\u0000' + album + '\u0000' + mediaId + '\u0000' + durationMs;
            if (key.equals(lastMetadataKey)) return;
            lastMetadataKey = key;

            JSONObject event = newEvent("metadata");
            event.put("title", title);
            event.put("artist", artist);
            event.put("album", album);
            event.put("mediaId", mediaId);
            event.put("durationMs", durationMs);
            write(event);
        } catch (Exception ex) {
            Logger.printException(() -> "onSetMetadata failure", ex);
        }
    }

    public static synchronized void onSetPlaybackState(PlaybackState state) {
        try {
            if (state == null) return;
            resetDedupIfNewFile();
            int playbackState = state.getState();
            long position = state.getPosition();
            float speed = state.getPlaybackSpeed();
            // The custom action names carry the shuffle and repeat modes ("Shuffle off", "Repeat one", ...).
            String actions = customActionNames(state);
            boolean actionsChanged = !actions.equals(lastActions);
            // The app keeps a non-fatal error message on later states too; log it only when it changes.
            CharSequence errorMessage = state.getErrorMessage();
            String error = errorMessage == null ? "" : errorMessage.toString();
            boolean errorChanged = !error.equals(lastError);
            if (playbackState == lastState && position == lastPosition && speed == lastSpeed
                    && !actionsChanged && !errorChanged) return;
            lastState = playbackState;
            lastPosition = position;
            lastSpeed = speed;
            lastActions = actions;
            lastError = error;

            JSONObject event = newEvent("state");
            event.put("state", playbackState);
            event.put("positionMs", position);
            event.put("positionUpdatedElapsedMs", state.getLastPositionUpdateTime());
            event.put("speed", (double) speed);
            event.put("activeQueueItemId", state.getActiveQueueItemId());
            if (actionsChanged) event.put("actions", actions);
            // An empty string means the error that was logged before has cleared.
            if (errorChanged) event.put("error", error);
            write(event);
        } catch (Exception ex) {
            Logger.printException(() -> "onSetPlaybackState failure", ex);
        }
    }

    public static synchronized void onPlaylistChanged(String videoId, String playlistId, int playlistIndex) {
        try {
            resetDedupIfNewFile();
            String key = videoId + '\u0000' + playlistId + '\u0000' + playlistIndex;
            if (key.equals(lastPlaylistKey)) return;
            lastPlaylistKey = key;

            JSONObject event = newEvent("request");
            event.put("videoId", videoId);
            event.put("playlistId", playlistId);
            event.put("playlistIndex", playlistIndex);
            write(event);
        } catch (Exception ex) {
            Logger.printException(() -> "onPlaylistChanged failure", ex);
        }
    }

    private static String customActionNames(PlaybackState state) {
        StringBuilder names = new StringBuilder();
        for (PlaybackState.CustomAction action : state.getCustomActions()) {
            if (names.length() > 0) names.append('|');
            names.append(action.getName());
        }
        return names.toString();
    }

    public static synchronized void onVideoStarted(String videoId) {
        try {
            // The hook can fire more than once for the same track; a replay is caught in onVideoTime.
            if (videoId == null || videoId.equals(currentVideoId)) return;
            writeEnd();
            beginTrack(videoId);
        } catch (Exception ex) {
            Logger.printException(() -> "onVideoStarted failure", ex);
        }
    }

    /** Called about once a second with the playback position of the current track. */
    public static synchronized void onVideoTime(long positionMs) {
        try {
            if (currentVideoId == null || positionMs < 0) return;
            if (lastTickPositionMs >= 0) {
                long delta = positionMs - lastTickPositionMs;
                // Repeat one, or the same track again: back at the start right after its end.
                // It must have really played this track, and the previous position must lie within
                // this track's length, so a late update of the previous track is not taken for it.
                // Tracks shorter than two windows are left out, or they would replay all the time.
                if (positionMs < REPLAY_WINDOW_MS && currentDurationMs >= 2 * REPLAY_WINDOW_MS
                        && playedMs > REPLAY_WINDOW_MS
                        && lastTickPositionMs >= currentDurationMs - REPLAY_WINDOW_MS
                        && lastTickPositionMs <= currentDurationMs + MAX_TICK_MS) {
                    String videoId = currentVideoId;
                    writeEnd();
                    beginTrack(videoId);
                    // The replay started a moment ago; count what already played of it.
                    playedMs = positionMs;
                    lastPlayedTime = System.currentTimeMillis();
                    lastTickPositionMs = positionMs;
                    return;
                }
                // Forward steps of normal playback count; pauses (0) and seeks (big jumps) do not.
                if (delta > 0 && delta <= MAX_TICK_MS) {
                    playedMs += delta;
                    lastPlayedTime = System.currentTimeMillis();
                }
            }
            lastTickPositionMs = positionMs;
        } catch (Exception ex) {
            Logger.printException(() -> "onVideoTime failure", ex);
        }
    }

    private static void beginTrack(String videoId) throws JSONException {
        currentVideoId = videoId;
        // Set by the video information hook right before the id hook, for this same track.
        currentDurationMs = VideoInformation.getVideoLength();
        playedMs = 0;
        lastTickPositionMs = -1;
        lastPlayedTime = 0;

        JSONObject event = newEvent("start");
        event.put("videoId", videoId);
        // The audio output is read on the writer thread, away from the hooks' lock.
        write(event, true);
    }

    /**
     * Closes the current track when the next one starts, so "t" is that moment; "lastPlayedT"
     * is when this track last moved forward. Not written when the app process dies mid-track,
     * nor for the last track before the app closes: the reader then uses the state events.
     */
    private static void writeEnd() throws JSONException {
        if (currentVideoId == null) return;
        JSONObject event = newEvent("end");
        event.put("videoId", currentVideoId);
        event.put("playedMs", playedMs);
        event.put("lastPositionMs", lastTickPositionMs);
        event.put("durationMs", currentDurationMs);
        if (lastPlayedTime > 0) event.put("lastPlayedT", lastPlayedTime);
        if (currentDurationMs > 0 && lastTickPositionMs >= 0) {
            event.put("reachedEnd", lastTickPositionMs >= currentDurationMs - END_MARGIN_MS);
        }
        write(event);
        currentVideoId = null;
    }

    /**
     * Where the track is heard and how loud, so plays on a muted phone, on a speaker for others
     * or cast to another device can be told apart. The selected media route gives cast and the
     * route name; the connected outputs give the kind of local output.
     */
    private static void putAudioOutput(JSONObject event) throws JSONException {
        Context context = Utils.getContext();
        if (context == null) return;

        String output = null;
        // Read on the writer thread: the framework MediaRouter only reads its selected route here,
        // and a route that changes at that moment only makes this one line out of date.
        MediaRouter router = (MediaRouter) context.getSystemService(Context.MEDIA_ROUTER_SERVICE);
        if (router != null) {
            // The app publishes its cast route as a remote user route, as CastFixesPatch relies on.
            MediaRouter.RouteInfo route = router.getSelectedRoute(MediaRouter.ROUTE_TYPE_USER);
            if (route != null && route.getPlaybackType() == MediaRouter.RouteInfo.PLAYBACK_TYPE_REMOTE) {
                output = "cast";
            } else {
                route = router.getSelectedRoute(MediaRouter.ROUTE_TYPE_LIVE_AUDIO);
            }
            if (route != null) {
                CharSequence name = route.getName(context);
                if (name != null) event.put("outputName", name.toString());
            }
        }

        AudioManager audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (audio == null) {
            if (output != null) event.put("output", output);
            return;
        }
        if (output == null) output = localOutput(audio);
        event.put("output", output);

        int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        if (max > 0) {
            event.put("volumePct", Math.round(100f * audio.getStreamVolume(AudioManager.STREAM_MUSIC) / max));
        }
    }

    /** Bluetooth first, then a wired or USB output, else the device's own speaker. */
    private static String localOutput(AudioManager audio) {
        String output = "speaker";
        for (AudioDeviceInfo device : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            switch (device.getType()) {
                case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
                case AudioDeviceInfo.TYPE_HEARING_AID:
                case AudioDeviceInfo.TYPE_BLE_HEADSET:
                case AudioDeviceInfo.TYPE_BLE_SPEAKER:
                    return "bluetooth";
                case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
                case AudioDeviceInfo.TYPE_WIRED_HEADSET:
                case AudioDeviceInfo.TYPE_USB_HEADSET:
                case AudioDeviceInfo.TYPE_USB_DEVICE:
                case AudioDeviceInfo.TYPE_USB_ACCESSORY:
                    output = "wired";
                    break;
                default:
                    break;
            }
        }
        return output;
    }

    public static synchronized void onLikeClicked(String serviceName, String videoId) {
        try {
            JSONObject event = newEvent("like");
            event.put("service", serviceName);
            event.put("videoId", videoId);
            write(event);
        } catch (Exception ex) {
            Logger.printException(() -> "onLikeClicked failure", ex);
        }
    }

    private static void resetDedupIfNewFile() {
        if (!newFileStarted) return;
        newFileStarted = false;
        lastMetadataKey = null;
        lastState = Integer.MIN_VALUE;
        lastPosition = Long.MIN_VALUE;
        lastSpeed = Float.NaN;
        lastActions = null;
        lastPlaylistKey = null;
        lastError = "";
    }

    private static JSONObject newEvent(String type) throws JSONException {
        return newEvent(type, System.currentTimeMillis());
    }

    private static JSONObject newEvent(String type, long time) throws JSONException {
        JSONObject event = new JSONObject();
        event.put("v", SCHEMA_VERSION);
        event.put("type", type);
        event.put("t", time);
        event.put("tzOffsetMin", TimeZone.getDefault().getOffset(time) / 60000);
        return event;
    }

    private static void write(JSONObject event) {
        write(event, false);
    }

    private static void write(JSONObject event, boolean withAudioOutput) {
        final long time = event.optLong("t", System.currentTimeMillis());
        // Without the output, the line is taken now, before the hooks change anything.
        final String fixedLine = withAudioOutput ? null : event.toString() + '\n';
        WRITER.execute(() -> {
            // An exception escaping a task of execute() would crash the app, so catch everything.
            try {
                String line = fixedLine;
                if (line == null) {
                    try {
                        putAudioOutput(event);
                    } catch (Exception ex) {
                        Logger.printException(() -> "Listening log audio output failure", ex);
                    }
                    line = event.toString() + '\n';
                }
                File file = logFile(time);
                StringBuilder text = new StringBuilder();
                // A session line opens every file and every app process, so each file names the
                // device and profile it came from and an app update shows up where it happened.
                if (!file.getName().equals(currentFileName) || file.length() == 0) {
                    currentFileName = file.getName();
                    text.append(newSessionEvent(time)).append('\n');
                    if (file.length() == 0) newFileStarted = true;
                }
                text.append(line);
                try (FileOutputStream out = new FileOutputStream(file, true)) {
                    out.write(text.toString().getBytes(StandardCharsets.UTF_8));
                }
            } catch (Throwable ex) {
                Logger.printException(() -> "Listening log write failure", ex);
            }
        });
    }

    private static JSONObject newSessionEvent(long time) throws JSONException {
        JSONObject event = newEvent("session", time);
        event.put("manufacturer", Build.MANUFACTURER);
        event.put("model", Build.MODEL);
        event.put("sdk", Build.VERSION.SDK_INT);
        // Android user (0 = owner, others = secondary profiles); app uids are user * 100000 + app id.
        event.put("androidUser", Process.myUid() / 100000);
        Context context = Utils.getContext();
        if (context != null) {
            try {
                event.put("appVersion", context.getPackageManager()
                        .getPackageInfo(context.getPackageName(), 0).versionName);
            } catch (PackageManager.NameNotFoundException ignored) {
                // The app's own package is always found; the field is left out if it is not.
            }
        }
        return event;
    }

    /** The file of the month the event happened in, so a line written after midnight stays put. */
    @SuppressWarnings("deprecation")
    private static File logFile(long time) throws IOException {
        Context context = Utils.getContext();
        if (context == null) throw new IOException("No context yet");
        // Android/media/<package>/ is shared storage, readable by a sync app with all-files access.
        File[] mediaDirs = context.getExternalMediaDirs();
        if (mediaDirs.length == 0 || mediaDirs[0] == null) {
            throw new IOException("No external media directory");
        }
        File dir = new File(mediaDirs[0], FOLDER);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("Could not create " + dir);
        }
        String month = new SimpleDateFormat("yyyy-MM", Locale.US).format(new Date(time));
        return new File(dir, "listening-" + month + ".jsonl");
    }
}
