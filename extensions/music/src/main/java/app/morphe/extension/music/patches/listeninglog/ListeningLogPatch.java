/*
 * Copyright 2026 nullrender.
 * Part of an unofficial fork of MorpheApp/morphe-patches.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches.listeninglog;

import android.content.Context;
import android.media.MediaMetadata;
import android.media.session.PlaybackState;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Objects;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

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
    private static final int SCHEMA_VERSION = 2;
    private static final String FOLDER = "listening-log";
    private static final ExecutorService WRITER = Executors.newSingleThreadExecutor();

    private static String lastMetadataKey;
    private static int lastState = Integer.MIN_VALUE;
    private static long lastPosition = Long.MIN_VALUE;
    private static float lastSpeed = Float.NaN;
    private static String lastActions;
    private static String lastPlaylistKey;
    private static String lastStartedVideoId;

    private ListeningLogPatch() {
    }

    public static void onSetMetadata(MediaMetadata metadata) {
        try {
            if (metadata == null) return;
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

    public static void onSetPlaybackState(PlaybackState state) {
        try {
            if (state == null) return;
            int playbackState = state.getState();
            long position = state.getPosition();
            float speed = state.getPlaybackSpeed();
            // The custom action names carry the shuffle and repeat modes ("Shuffle off", "Repeat one", ...).
            String actions = customActionNames(state);
            boolean actionsChanged = !actions.equals(lastActions);
            if (playbackState == lastState && position == lastPosition && speed == lastSpeed && !actionsChanged) return;
            lastState = playbackState;
            lastPosition = position;
            lastSpeed = speed;
            lastActions = actions;

            JSONObject event = newEvent("state");
            event.put("state", playbackState);
            event.put("positionMs", position);
            event.put("positionUpdatedElapsedMs", state.getLastPositionUpdateTime());
            event.put("speed", (double) speed);
            event.put("activeQueueItemId", state.getActiveQueueItemId());
            if (actionsChanged) event.put("actions", actions);
            CharSequence error = state.getErrorMessage();
            if (error != null) event.put("error", error.toString());
            write(event);
        } catch (Exception ex) {
            Logger.printException(() -> "onSetPlaybackState failure", ex);
        }
    }

    public static void onPlaylistChanged(String videoId, String playlistId, int playlistIndex) {
        try {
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

    public static void onVideoStarted(String videoId) {
        try {
            // The hook can fire more than once for the same track; keep only the change.
            if (videoId == null || videoId.equals(lastStartedVideoId)) return;
            lastStartedVideoId = videoId;

            JSONObject event = newEvent("start");
            event.put("videoId", videoId);
            write(event);
        } catch (Exception ex) {
            Logger.printException(() -> "onVideoStarted failure", ex);
        }
    }

    public static void onLikeClicked(String serviceName, String videoId) {
        try {
            JSONObject event = newEvent("like");
            event.put("service", serviceName);
            event.put("videoId", videoId);
            write(event);
        } catch (Exception ex) {
            Logger.printException(() -> "onLikeClicked failure", ex);
        }
    }

    private static JSONObject newEvent(String type) throws JSONException {
        long now = System.currentTimeMillis();
        JSONObject event = new JSONObject();
        event.put("v", SCHEMA_VERSION);
        event.put("type", type);
        event.put("t", now);
        event.put("tzOffsetMin", TimeZone.getDefault().getOffset(now) / 60000);
        return event;
    }

    private static void write(JSONObject event) {
        final String line = event.toString() + '\n';
        WRITER.execute(() -> {
            try {
                File file = logFile();
                try (FileOutputStream out = new FileOutputStream(file, true)) {
                    out.write(line.getBytes(StandardCharsets.UTF_8));
                }
            } catch (IOException ex) {
                Logger.printException(() -> "Listening log write failure", ex);
            }
        });
    }

    @SuppressWarnings("deprecation")
    private static File logFile() throws IOException {
        Context context = Objects.requireNonNull(Utils.getContext());
        // Android/media/<package>/ is shared storage, readable by a sync app with all-files access.
        File[] mediaDirs = context.getExternalMediaDirs();
        if (mediaDirs.length == 0 || mediaDirs[0] == null) {
            throw new IOException("No external media directory");
        }
        File dir = new File(mediaDirs[0], FOLDER);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("Could not create " + dir);
        }
        String month = new SimpleDateFormat("yyyy-MM", Locale.US).format(new Date());
        return new File(dir, "listening-" + month + ".jsonl");
    }
}
