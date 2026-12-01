package research.vsr.mq;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.quality.MediaQualityContract;
import android.media.quality.MediaQualityManager;
import android.media.quality.ParameterCapability;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

public class FrameworkProbe extends Activity {
    private static final Pattern RUN_ID_PATTERN = Pattern.compile("^[0-9a-f]{32}$");

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Intent intent = getIntent();
        String runId = intent != null ? intent.getStringExtra("runId") : null;
        if (runId == null && intent != null) {
            runId = intent.getStringExtra("run_id");
        }
        if (runId == null || !RUN_ID_PATTERN.matcher(runId).matches()) {
            finish();
            return;
        }

        File filesDir = getFilesDir();
        if (filesDir == null) {
            finish();
            return;
        }

        File claimFile = new File(filesDir, runId + ".claim");
        try {
            if (!claimFile.createNewFile()) {
                finish();
                return;
            }
        } catch (Exception e) {
            finish();
            return;
        }

        ProbeResult probe;
        if (Build.VERSION.SDK_INT >= 36) {
            probe = Api36.probe(this);
        } else {
            probe = new ProbeResult("UNSUPPORTED", "UNKNOWN", "UNKNOWN");
        }

        try {
            JSONObject json = new JSONObject();
            json.put("sdk", Build.VERSION.SDK_INT);
            json.put("model", Build.MODEL);
            json.put("uid", Process.myUid());
            json.put("leanback", getPackageManager().hasSystemFeature(PackageManager.FEATURE_LEANBACK));
            json.put("television", getPackageManager().hasSystemFeature(PackageManager.FEATURE_TELEVISION));
            json.put("runId", runId);
            json.put("manager", probe.manager);
            json.put("globalStatus", probe.globalStatus);
            json.put("parameterCapability", probe.paramCapability);
            json.put("isSuperResolutionEnabled", probe.globalStatus);
            json.put("isSupported", probe.paramCapability);

            File targetFile = new File(filesDir, runId + ".json");
            File tmpFile = new File(filesDir, runId + ".json.tmp");
            try (FileOutputStream fos = new FileOutputStream(tmpFile)) {
                fos.write(json.toString().getBytes(StandardCharsets.UTF_8));
                fos.flush();
                fos.getFD().sync();
            }
            if (!tmpFile.renameTo(targetFile)) {
                return;
            }
        } catch (Exception ignored) {
        } finally {
            finish();
        }
    }

    private static class ProbeResult {
        final String manager;
        final String globalStatus;
        final String paramCapability;

        ProbeResult(String manager, String globalStatus, String paramCapability) {
            this.manager = manager;
            this.globalStatus = globalStatus;
            this.paramCapability = paramCapability;
        }
    }

    private static class Api36 {
        static ProbeResult probe(Context context) {
            String managerStatus = "ABSENT";
            String globalStatus = "UNKNOWN";
            String paramStatus = "UNKNOWN";

            MediaQualityManager mq = null;
            try {
                mq = context.getSystemService(MediaQualityManager.class);
                managerStatus = (mq != null) ? "PRESENT" : "ABSENT";
            } catch (Throwable t) {
                managerStatus = "EXCEPTION";
            }

            if (mq != null) {
                try {
                    globalStatus = String.valueOf(mq.isSuperResolutionEnabled());
                } catch (Throwable t) {
                    globalStatus = "EXCEPTION";
                }

                try {
                    List<ParameterCapability> caps = mq.getParameterCapabilities(
                        Collections.singletonList(MediaQualityContract.PictureQuality.PARAMETER_AUTO_SUPER_RESOLUTION_ENABLED)
                    );
                    if (caps == null) {
                        paramStatus = "NULL";
                    } else {
                        boolean found = false;
                        for (ParameterCapability cap : caps) {
                            if (cap != null && MediaQualityContract.PictureQuality.PARAMETER_AUTO_SUPER_RESOLUTION_ENABLED.equals(cap.getParameterName())) {
                                paramStatus = String.valueOf(cap.isSupported());
                                found = true;
                                break;
                            }
                        }
                        if (!found) {
                            paramStatus = "UNKNOWN";
                        }
                    }
                } catch (Throwable t) {
                    paramStatus = "EXCEPTION";
                }
            }

            return new ProbeResult(managerStatus, globalStatus, paramStatus);
        }
    }
}
