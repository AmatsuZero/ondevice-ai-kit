package research.vsr.media3;

import android.app.Activity;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.SurfaceView;
import androidx.annotation.Nullable;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.effect.DefaultGlFrameProcessor;
import androidx.media3.effect.playservices.EnhancementSessionDecorator;
import androidx.media3.transformer.Composition;
import androidx.media3.transformer.CompositionPlayer;
import androidx.media3.transformer.EditedMediaItem;
import androidx.media3.transformer.EditedMediaItemSequence;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.util.Collections;
import java.util.regex.Pattern;
import org.json.JSONException;
import org.json.JSONObject;

public class PreviewProbe extends Activity {

    private static final Pattern RUN_ID_PATTERN = Pattern.compile("^[0-9a-f]{32}$");
    private static final long TIMEOUT_MS = 55_000L;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private String runId;
    private String mode;
    private CompositionPlayer player;
    private boolean terminalWritten = false;
    private boolean firstFrameRendered = false;

    private final Runnable timeoutRunnable = () -> {
        if (!terminalWritten && runId != null) {
            long pos = player != null ? player.getCurrentPosition() : -1;
            recordEvent("timeout", pos, "TIMEOUT", "Playback timed out after 55s", null);
            writeTerminalAndRelease("timeout", "TIMEOUT", "Playback timed out after 55s");
        }
    };

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        String rawRunId = getIntent().getStringExtra("runId");
        String rawMode = getIntent().getStringExtra("mode");

        if (rawRunId == null || !RUN_ID_PATTERN.matcher(rawRunId).matches()) {
            finish();
            return;
        }

        if (rawMode == null || (!"original".equals(rawMode) && !"upscale".equals(rawMode))) {
            finish();
            return;
        }

        this.runId = rawRunId;
        this.mode = rawMode;

        SurfaceView surfaceView = new SurfaceView(this);
        setContentView(surfaceView);

        mainHandler.postDelayed(timeoutRunnable, TIMEOUT_MS);

        try {
            Uri fixtureUri = Uri.parse("android.resource://" + getPackageName() + "/" + R.raw.fixture);
            EditedMediaItem item = new EditedMediaItem.Builder(MediaItem.fromUri(fixtureUri)).setDurationUs(30_000_000L).build();
            EditedMediaItemSequence sequence = EditedMediaItemSequence.withAudioAndVideoFrom(Collections.singletonList(item));
            Composition composition = new Composition.Builder(sequence).build();

            CompositionPlayer.Builder playerBuilder = new CompositionPlayer.Builder(this);
            if ("upscale".equals(mode)) {
                DefaultGlFrameProcessor.Factory base =
                        new DefaultGlFrameProcessor.Factory.Builder(this).build();
                EnhancementSessionDecorator.Factory decorator =
                        new EnhancementSessionDecorator.Builder(this, base)
                                .setTonemappingEnabled(false)
                                .setDeblurAndDenoiseVideoEnabled(false)
                                .setUpscaleVideoEnabled(true)
                                .build();
                playerBuilder.setFrameProcessorFactory(decorator);
            }

            player = playerBuilder.build();
            player.addListener(new Player.Listener() {
                @Override
                public void onPlaybackStateChanged(int playbackState) {
                    long pos = player != null ? player.getCurrentPosition() : -1;
                    recordEvent("playback_state_changed", pos, null, null, playbackState);
                    if (playbackState == Player.STATE_ENDED) {
                        writeTerminalAndRelease("ended", null, null);
                    }
                }

                @Override
                public void onPlayerError(PlaybackException error) {
                    long pos = player != null ? player.getCurrentPosition() : -1;
                    String codeName = error != null ? error.getErrorCodeName() : "UNKNOWN";
                    String msg = error != null ? error.getMessage() : "PlaybackException";
                    recordEvent("player_error", pos, codeName, msg, null);
                    writeTerminalAndRelease("error", codeName, msg);
                }

                @Override
                public void onRenderedFirstFrame() {
                    firstFrameRendered = true;
                    long pos = player != null ? player.getCurrentPosition() : -1;
                    recordEvent("rendered_first_frame", pos, null, null, null);
                }
            });

            recordEvent("init", 0, null, null, null);

            player.setVideoSurfaceView(surfaceView);
            player.setComposition(composition);
            player.prepare();
            player.play();

        } catch (Throwable t) {
            String codeName = t.getClass().getSimpleName();
            String msg = t.getMessage() != null ? t.getMessage() : t.toString();
            recordEvent("init_error", -1, codeName, msg, null);
            writeTerminalAndRelease("error", codeName, msg);
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (!terminalWritten && runId != null) {
            long pos = player != null ? player.getCurrentPosition() : -1;
            recordEvent("stop", pos, null, null, null);
            writeTerminalAndRelease("stopped", null, null);
        } else if (player != null) {
            player.release();
            player = null;
        }
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacks(timeoutRunnable);
        if (player != null) {
            player.release();
            player = null;
        }
        super.onDestroy();
    }

    private void recordEvent(
            String eventName,
            long positionMs,
            @Nullable String errorCodeName,
            @Nullable String message,
            @Nullable Integer playbackState) {
        if (runId == null) {
            return;
        }
        try {
            JSONObject obj = new JSONObject();
            obj.put("mode", mode);
            obj.put("event", eventName);
            obj.put("elapsedRealtime", SystemClock.elapsedRealtime());
            obj.put("positionMs", positionMs);
            if (errorCodeName != null) {
                obj.put("errorCodeName", errorCodeName);
            }
            if (message != null) {
                obj.put("message", message);
            }
            if (playbackState != null) {
                obj.put("playbackState", playbackState);
            }

            File logFile = new File(getFilesDir(), runId + ".jsonl");
            try (FileWriter writer = new FileWriter(logFile, true)) {
                writer.write(obj.toString() + "\n");
                writer.flush();
            }
        } catch (IOException | JSONException ignored) {
        }
    }

    private void writeTerminalAndRelease(
            String reason,
            @Nullable String errorCodeName,
            @Nullable String errorMessage) {
        if (terminalWritten || runId == null) {
            return;
        }
        terminalWritten = true;
        mainHandler.removeCallbacks(timeoutRunnable);

        long pos = player != null ? player.getCurrentPosition() : -1;
        try {
            JSONObject terminal = new JSONObject();
            terminal.put("runId", runId);
            terminal.put("mode", mode);
            terminal.put("terminalReason", reason);
            terminal.put("elapsedRealtime", SystemClock.elapsedRealtime());
            terminal.put("positionMs", pos);
            terminal.put("firstFrameRendered", firstFrameRendered);
            if (errorCodeName != null) {
                terminal.put("errorCodeName", errorCodeName);
            }
            if (errorMessage != null) {
                terminal.put("message", errorMessage);
            }

            File terminalFile = new File(getFilesDir(), runId + ".terminal.json");
            try (FileWriter writer = new FileWriter(terminalFile, false)) {
                writer.write(terminal.toString() + "\n");
                writer.flush();
            }
        } catch (IOException | JSONException ignored) {
        }

        if (player != null) {
            player.release();
            player = null;
        }
    }
}
