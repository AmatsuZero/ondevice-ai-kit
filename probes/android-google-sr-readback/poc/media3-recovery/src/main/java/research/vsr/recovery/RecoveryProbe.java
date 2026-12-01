package research.vsr.recovery;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.PixelCopy;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.FrameLayout;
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
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Collections;

public class RecoveryProbe extends Activity {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private FrameLayout root;
    private SurfaceView currentSurfaceView;
    private CompositionPlayer currentPlayer;
    private String runId;
    private String mode;
    private long startTimeMs;
    private long checkpointMs = -1;
    private int generation = 0;
    private int releaseCount = 0;
    private int fallbackCount = 0;
    private boolean terminalPublished = false;
    private boolean firstFrameObserved = false;
    private String phase = "init";
    private boolean validLaunch = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String modeExtra = getIntent().getStringExtra("mode");
        if (!"control".equals(modeExtra) && !"attempt".equals(modeExtra)) {
            finish();
            return;
        }
        String id = getIntent().getStringExtra("runId");
        if (id == null || !id.matches("^[0-9a-f]{32}$")) {
            finish();
            return;
        }
        try {
            if (new File(getFilesDir(), id + ".jsonl").exists()
                || new File(getFilesDir(), id + ".terminal.json").exists()
                || !new File(getFilesDir(), id + ".lock").createNewFile()) {
                finish();
                return;
            }
        } catch (Exception e) {
            finish();
            return;
        }
        validLaunch = true;
        runId = id;
        mode = modeExtra;
        startTimeMs = SystemClock.elapsedRealtime();

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        setContentView(root);

        handler.postDelayed(() -> terminate("WATCHDOG_TIMEOUT", null), 65_000L);
        logEvent("launch", "Run started: mode=" + mode, null);
        initStage1();
    }

    private SurfaceView create16x9SurfaceView() {
        SurfaceView sv = new SurfaceView(this) {
            @Override
            protected void onMeasure(int wSpec, int hSpec) {
                int w = MeasureSpec.getSize(wSpec);
                int h = MeasureSpec.getSize(hSpec);
                if (w > 0 && h > 0) {
                    if (w * 9 > h * 16) w = h * 16 / 9;
                    else h = w * 9 / 16;
                }
                setMeasuredDimension(w, h);
            }
        };
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER);
        sv.setLayoutParams(lp);
        return sv;
    }

    private Composition buildComposition() {
        int resId = getResources().getIdentifier("fixture", "raw", getPackageName());
        Uri uri = Uri.parse("android.resource://" + getPackageName() + "/" + resId);
        EditedMediaItem item = new EditedMediaItem.Builder(MediaItem.fromUri(uri)).setDurationUs(30_000_000L).build();
        EditedMediaItemSequence seq = EditedMediaItemSequence.withAudioAndVideoFrom(Collections.singletonList(item));
        return new Composition.Builder(seq).build();
    }

    private CompositionPlayer createCompositionPlayer(boolean enhanced) {
        CompositionPlayer.Builder b = new CompositionPlayer.Builder(this);
        if (enhanced) {
            b.setFrameProcessorFactory(new EnhancementSessionDecorator.Builder(this,
                new DefaultGlFrameProcessor.Factory.Builder(this).build())
                .setTonemappingEnabled(false)
                .setDeblurAndDenoiseVideoEnabled(false)
                .setUpscaleVideoEnabled(true)
                .build());
            logEvent("processor_request", "EnhancementSessionDecorator upscaleVideoEnabled=true", null);
        }
        return b.build();
    }

    private void initStage1() {
        phase = "original_playback";
        final int gen = ++generation;
        SurfaceView sv = create16x9SurfaceView();
        currentSurfaceView = sv;
        root.addView(sv);
        sv.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                if (gen != generation || terminalPublished) return;
                try {
                    CompositionPlayer player = new CompositionPlayer.Builder(RecoveryProbe.this).build();
                    currentPlayer = player;
                    player.setVideoSurfaceView(sv);
                    player.addListener(new Player.Listener() {
                        @Override
                        public void onRenderedFirstFrame() {
                            if (gen != generation || terminalPublished) return;
                            firstFrameObserved = true;
                            logEvent("first_frame", null, null);
                        }
                        @Override
                        public void onPlayerError(PlaybackException error) {
                            if (gen != generation || terminalPublished) return;
                            handler.post(() -> {
                                if (gen != generation || terminalPublished) return;
                                terminate("Original playback error: " + error.getErrorCodeName(), error);
                            });
                        }
                    });
                    player.setComposition(buildComposition(), 0L);
                    player.prepare();
                    player.play();
                    logEvent("start", "Original player started", null);
                    pollOriginalPlayback(gen, player, sv);
                } catch (Throwable t) {
                    terminate("Original init error: " + t.getMessage(), t);
                }
            }
            @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hgt) {}
            @Override public void surfaceDestroyed(SurfaceHolder h) {}
        });
    }

    private void pollOriginalPlayback(int gen, CompositionPlayer player, SurfaceView sv) {
        if (gen != generation || terminalPublished) return;
        long pos = player.getCurrentPosition();
        if (firstFrameObserved && pos >= 3000) {
            player.pause();
            checkpointMs = player.getCurrentPosition();
            phase = "paused_before";
            logEvent("checkpoint_saved", "pos=" + checkpointMs, null);
            handler.postDelayed(() -> {
                if (gen != generation || terminalPublished) return;
                captureBitmap(sv, runId + "-before.png", gen, this::switchToReplacement);
            }, 150);
        } else {
            handler.postDelayed(() -> pollOriginalPlayback(gen, player, sv), 35);
        }
    }

    private void switchToReplacement() {
        releasePlayer();
        if (currentSurfaceView != null && currentSurfaceView.getParent() != null) {
            root.removeView(currentSurfaceView);
            currentSurfaceView = null;
        }
        final int gen = ++generation;
        phase = "replacement_setup";
        SurfaceView sv = create16x9SurfaceView();
        currentSurfaceView = sv;
        root.addView(sv);
        sv.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                if (gen != generation || terminalPublished) return;
                startReplacementPlayer(gen, checkpointMs, "attempt".equals(mode) && fallbackCount == 0, sv);
            }
            @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hgt) {}
            @Override public void surfaceDestroyed(SurfaceHolder h) {}
        });
    }

    private void handleFallback(int gen, String code, Throwable error) {
        if (gen != generation || terminalPublished) return;
        fallbackCount++;
        logEvent("fallback", code, error);
        switchToReplacement();
    }

    private void startReplacementPlayer(int gen, long startPos, boolean enhanced, SurfaceView sv) {
        try {
            Composition comp = buildComposition();
            CompositionPlayer player = createCompositionPlayer(enhanced);
            currentPlayer = player;
            player.setVideoSurfaceView(sv);
            player.addListener(new Player.Listener() {
                private boolean resumeFrameCaptured = false;
                @Override
                public void onRenderedFirstFrame() {
                    if (gen != generation || terminalPublished || resumeFrameCaptured) return;
                    resumeFrameCaptured = true;
                    logEvent("first_frame_replacement", "paused at checkpoint", null);
                    handler.postDelayed(() -> {
                        if (gen != generation || terminalPublished) return;
                        captureBitmap(sv, runId + "-resume.png", gen, () -> {
                            if (gen != generation || terminalPublished) return;
                            phase = "playing_advanced";
                            player.play();
                            logEvent("play_advanced", "checkpoint=" + checkpointMs, null);
                            pollForAdvanced(gen, player, sv);
                        });
                    }, 150);
                }
                @Override
                public void onPlayerError(PlaybackException error) {
                    if (gen != generation || terminalPublished) return;
                    handler.post(() -> {
                        if (gen != generation || terminalPublished) return;
                        if (enhanced && fallbackCount == 0) {
                            handleFallback(gen, error.getErrorCodeName(), error);
                        } else {
                            terminate("Playback error: " + error.getErrorCodeName(), error);
                        }
                    });
                }
                @Override
                public void onPlaybackStateChanged(int state) {
                    if (gen != generation || terminalPublished) return;
                    if (state == Player.STATE_ENDED) handler.post(() -> {
                        if (gen != generation || terminalPublished) return;
                        terminate("STATE_ENDED", null);
                    });
                }
            });

            player.setComposition(comp, startPos);
            player.prepare();
            logEvent("replacement_prepared", "enhanced=" + enhanced + " startPos=" + startPos, null);
        } catch (Throwable t) {
            if (enhanced && fallbackCount == 0) {
                String code = (t instanceof PlaybackException) ? ((PlaybackException) t).getErrorCodeName() : t.getClass().getSimpleName();
                handleFallback(gen, code, t);
            } else {
                terminate("Composition build failed", t);
            }
        }
    }

    private void pollForAdvanced(int gen, CompositionPlayer player, SurfaceView sv) {
        if (gen != generation || terminalPublished) return;
        long pos = player.getCurrentPosition();
        if (pos >= checkpointMs + 1200) {
            player.pause();
            phase = "paused_advanced";
            logEvent("pause_advanced", "pos=" + pos, null);
            handler.postDelayed(() -> {
                if (gen != generation || terminalPublished) return;
                captureBitmap(sv, runId + "-advanced.png", gen, () -> {
                    if (gen != generation || terminalPublished) return;
                    phase = "playing_to_end";
                    player.play();
                    logEvent("play_to_end", null, null);
                });
            }, 150);
        } else {
            handler.postDelayed(() -> pollForAdvanced(gen, player, sv), 35);
        }
    }

    private void captureBitmap(SurfaceView sv, String filename, int gen, Runnable onDone) {
        Bitmap bmp = Bitmap.createBitmap(960, 540, Bitmap.Config.ARGB_8888);
        boolean[] finished = new boolean[]{false};
        Runnable timeout = () -> {
            if (!finished[0]) {
                finished[0] = true;
                if (gen != generation || terminalPublished) return;
                terminate("PixelCopy timeout: " + filename, null);
            }
        };
        handler.postDelayed(timeout, 2000L);

        try {
            PixelCopy.request(sv, bmp, result -> handler.post(() -> {
                if (finished[0] || gen != generation || terminalPublished || isFinishing() || isDestroyed()) return;
                finished[0] = true;
                handler.removeCallbacks(timeout);
                if (result == PixelCopy.SUCCESS) {
                    try (FileOutputStream fos = new FileOutputStream(new File(getFilesDir(), filename))) {
                        if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)) {
                            terminate("Failed saving " + filename, null);
                            return;
                        }
                        logEvent("capture_success", filename + " status=" + result, null);
                        if (onDone != null) onDone.run();
                    } catch (Exception e) {
                        terminate("Failed saving " + filename, e);
                    }
                } else {
                    terminate("PixelCopy status " + result + " on " + filename, null);
                }
            }), handler);
        } catch (Exception e) {
            finished[0] = true;
            handler.removeCallbacks(timeout);
            if (gen != generation || terminalPublished) return;
            terminate("PixelCopy request failed: " + filename, e);
        }
    }

    private void releasePlayer() {
        if (currentPlayer != null) {
            CompositionPlayer p = currentPlayer;
            currentPlayer = null;
            try {
                p.release();
                releaseCount++;
                logEvent("release", "Player released", null);
            } catch (Exception e) {
                logEvent("release_error", e.getMessage(), e);
            }
        }
    }

    private synchronized void terminate(String reason, Throwable error) {
        if (terminalPublished) return;
        terminalPublished = true;
        phase = "terminal";
        handler.removeCallbacksAndMessages(null);
        long endPos = (currentPlayer != null) ? currentPlayer.getCurrentPosition() : -1;
        logEvent("terminal", reason, error);
        releasePlayer();
        if (currentSurfaceView != null && currentSurfaceView.getParent() != null) {
            root.removeView(currentSurfaceView);
            currentSurfaceView = null;
        }
        int actualGen = generation;
        generation++;

        String json = "{\n" +
            "  \"reason\": \"" + escape(reason) + "\",\n" +
            "  \"runId\": \"" + runId + "\",\n" +
            "  \"mode\": \"" + mode + "\",\n" +
            "  \"checkpointMs\": " + checkpointMs + ",\n" +
            "  \"generationCount\": " + actualGen + ",\n" +
            "  \"fallbackCount\": " + fallbackCount + ",\n" +
            "  \"positionAtEnd\": " + endPos + ",\n" +
            "  \"releaseCount\": " + releaseCount + "\n" +
            "}\n";

        File target = new File(getFilesDir(), runId + ".terminal.json");
        File tmp = new File(getFilesDir(), runId + ".terminal.tmp");
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(json.getBytes(StandardCharsets.UTF_8));
                fos.flush();
            }
            if (!tmp.renameTo(target)) {
                tmp.delete();
            }
        } catch (Exception ignored) {
            tmp.delete();
        }
    }

    private void logEvent(String action, String details, Throwable error) {
        long elapsed = SystemClock.elapsedRealtime() - startTimeMs;
        long pos = (currentPlayer != null) ? currentPlayer.getCurrentPosition() : -1;
        StringBuilder sb = new StringBuilder("{");
        sb.append("\"runId\":\"").append(runId).append("\",")
          .append("\"mode\":\"").append(mode).append("\",")
          .append("\"phase\":\"").append(phase).append("\",")
          .append("\"generation\":").append(generation).append(",")
          .append("\"elapsedMs\":").append(elapsed).append(",")
          .append("\"positionMs\":").append(pos).append(",")
          .append("\"checkpointMs\":").append(checkpointMs).append(",")
          .append("\"action\":\"").append(action).append("\"");
        if (details != null) sb.append(",\"details\":\"").append(escape(details)).append("\"");
        if (error != null) {
            sb.append(",\"error\":\"").append(escape(error.getMessage())).append("\"");
            sb.append(",\"causeChain\":\"").append(escape(getCauseChain(error))).append("\"");
        }
        sb.append("}\n");
        try (FileOutputStream fos = new FileOutputStream(new File(getFilesDir(), runId + ".jsonl"), true)) {
            fos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {}
    }

    private String getCauseChain(Throwable t) {
        StringBuilder sb = new StringBuilder();
        while (t != null) {
            if (sb.length() > 0) sb.append(" -> ");
            sb.append(t.getClass().getName()).append(": ").append(t.getMessage());
            t = t.getCause();
        }
        return sb.toString();
    }

    private String escape(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (!validLaunch) return;
        terminate("ACTIVITY_STOPPED", null);
    }
}
