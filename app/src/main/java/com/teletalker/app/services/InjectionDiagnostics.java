package com.teletalker.app.services;

import android.content.Context;
import android.media.AudioManager;
import android.os.Build;
import android.util.Log;

import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;
import com.google.firebase.firestore.FirebaseFirestore;
import com.google.firebase.firestore.SetOptions;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * One-shot audio-injection diagnostics for remote debugging.
 *
 * The client's test device (Galaxy A52s 5G, Snapdragon 778G, Android 14 / One UI 6)
 * is not reachable for logcat, so this captures the full audio picture that decides
 * whether the tinyalsa "Incall_Music" uplink path can work — the mixer control list,
 * the PCM device table, SELinux state, and whether the app actually holds the
 * privileged permissions — and uploads it to Firestore.
 *
 * Written under users/{uid}.audioProbe (merge) so the existing "owner can write own
 * doc" security rule applies; no firestore.rules change is needed. Kept separate
 * from the runtime-stats "audioDiag" field. Latest capture wins; read it from the
 * Firebase console.
 *
 * This only reads state; it changes nothing on the device.
 */
public final class InjectionDiagnostics {

    private static final String TAG = "InjectionDiagnostics";
    private static final int CMD_TIMEOUT_SEC = 6;
    private static final int MAX_FIELD_CHARS = 200_000; // keep well under Firestore's 1 MB doc cap

    private static final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "InjectionDiagnostics");
        t.setDaemon(true);
        return t;
    });

    private InjectionDiagnostics() {}

    /**
     * Record which injection strategy actually won on this device (tinyalsa_fifo,
     * platform_uplink, or none) plus a short detail. Written to its own field
     * users/{uid}.injectionResult so it does not clobber the audioProbe device
     * dump, and is readable without logcat.
     */
    public static void logActiveStrategy(Context context, String strategy, String detail) {
        executor.execute(() -> {
            try {
                FirebaseUser user = FirebaseAuth.getInstance().getCurrentUser();
                if (user == null) return;
                Map<String, Object> result = new HashMap<>();
                result.put("activeStrategy", strategy);
                result.put("activeStrategyDetail", detail);
                result.put("activeStrategyAt", System.currentTimeMillis());
                result.put("model", Build.MODEL);
                result.put("sdkInt", Build.VERSION.SDK_INT);
                Map<String, Object> wrapper = new HashMap<>();
                wrapper.put("injectionResult", result);
                FirebaseFirestore.getInstance()
                        .collection("users")
                        .document(user.getUid())
                        .set(wrapper, SetOptions.merge())
                        .addOnFailureListener(e -> Log.e(TAG, "strategy log failed: " + e.getMessage()));
            } catch (Throwable t) {
                Log.e(TAG, "logActiveStrategy failed", t);
            }
        });
    }

    /**
     * Per-call injection telemetry: how much real PCM the app pushed into the
     * uplink FIFO, write failures, and the startup test-tone byte count. Written
     * to its own field users/{uid}.injectionStats (merge) so it does not clobber
     * audioProbe or injectionResult. Lets us tell remotely whether the app fed
     * the pipe and whether the far-end test beep was sent.
     */
    public static void logInjectionStats(Context context, long pipeBytesWritten,
                                         long pipeWriteCount, long pipeWriteFailures,
                                         long testToneBytesPlayed) {
        executor.execute(() -> {
            try {
                FirebaseUser user = FirebaseAuth.getInstance().getCurrentUser();
                if (user == null) return;
                Map<String, Object> stats = new HashMap<>();
                stats.put("pipeBytesWritten", pipeBytesWritten);
                stats.put("pipeWriteCount", pipeWriteCount);
                stats.put("pipeWriteFailures", pipeWriteFailures);
                stats.put("testToneBytesPlayed", testToneBytesPlayed);
                stats.put("at", System.currentTimeMillis());
                stats.put("model", Build.MODEL);
                stats.put("sdkInt", Build.VERSION.SDK_INT);
                Map<String, Object> wrapper = new HashMap<>();
                wrapper.put("injectionStats", stats);
                FirebaseFirestore.getInstance()
                        .collection("users")
                        .document(user.getUid())
                        .set(wrapper, SetOptions.merge())
                        .addOnFailureListener(e -> Log.e(TAG, "injection stats log failed: " + e.getMessage()));
            } catch (Throwable t) {
                Log.e(TAG, "logInjectionStats failed", t);
            }
        });
    }

    /** Capture the device audio state and upload it. Safe to call on a call thread; runs async. */
    public static void captureAndUpload(Context context, String trigger) {
        final Context app = context.getApplicationContext();
        executor.execute(() -> {
            try {
                Map<String, Object> data = collect(app, trigger);
                upload(data);
            } catch (Throwable t) {
                Log.e(TAG, "diagnostics capture failed", t);
            }
        });
    }

    private static Map<String, Object> collect(Context context, String trigger) {
        Map<String, Object> d = new HashMap<>();
        d.put("trigger", trigger);
        d.put("capturedAt", System.currentTimeMillis());

        // --- device / SoC ---
        d.put("model", Build.MODEL);
        d.put("manufacturer", Build.MANUFACTURER);
        d.put("hardware", Build.HARDWARE);
        d.put("boardPlatform", getprop("ro.board.platform"));
        d.put("socModel", firstNonEmpty(getprop("ro.vendor.qti.soc_name"), getprop("ro.soc.model")));
        d.put("androidRelease", Build.VERSION.RELEASE);
        d.put("sdkInt", Build.VERSION.SDK_INT);
        d.put("cpuAbi", Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "");
        d.put("fingerprint", Build.FINGERPRINT);

        // --- platform uplink-injection API (why the AOSP path failed) ---
        d.put("pstnInterceptable", isPstnCallAudioInterceptable(context));

        // --- security / privilege state ---
        d.put("selinux", rootCmd("getenforce"));
        d.put("privappEnforcement", getprop("ro.control_privapp_permissions"));
        d.put("privPerms", rootCmd(
                "dumpsys package com.teletalker.app | grep -iE "
                        + "'CAPTURE_AUDIO_OUTPUT|MODIFY_PHONE_STATE|CALL_PRIVILEGED|CONTROL_INCALL_EXPERIENCE|CALL_AUDIO_INTERCEPTION'"));
        d.put("appops", rootCmd(
                "for op in RECORD_AUDIO PHONE_CALL_MICROPHONE RECORD_AUDIO_OUTPUT; do "
                        + "echo \"$op=$(appops get com.teletalker.app $op 2>/dev/null | head -1)\"; done"));

        // --- injection toolchain + the KEY mixer control list ---
        String tinymix = "TM=$(command -v tinymix 2>/dev/null); "
                + "[ -z \"$TM\" ] && [ -x /system/bin/tinymix ] && TM=/system/bin/tinymix; "
                + "[ -z \"$TM\" ] && [ -x /data/local/tmp/call_injector/tinymix ] && TM=/data/local/tmp/call_injector/tinymix; "
                + "echo \"tinymix=$TM\"; ";
        d.put("tinymixControls", rootCmd(tinymix + "\"$TM\" controls 2>/dev/null"));
        d.put("incallCandidates", rootCmd(tinymix
                + "\"$TM\" controls 2>/dev/null | grep -iE 'incall|call.?rec|voice.*music|music.*mixer|multimedia'"));

        // --- PCM device tables (to resolve the real Tx/playback device) ---
        d.put("procAsoundPcm", rootCmd("cat /proc/asound/pcm 2>/dev/null"));
        d.put("procAsoundCards", rootCmd("cat /proc/asound/cards 2>/dev/null"));

        // --- what the module's own detection found, if present ---
        d.put("mixerConfig", rootCmd("cat /data/local/tmp/call_injector/mixer_config.txt 2>/dev/null"));
        d.put("detectionLog", rootCmd("tail -40 /data/local/tmp/call_injector/detection.log 2>/dev/null"));
        d.put("injectionLog", rootCmd("tail -40 /data/local/tmp/call_injector/injection.log 2>/dev/null"));
        d.put("modulePresent", rootCmd(
                "test -d /data/adb/modules/com.teletalker.app && ls -1 /data/adb/modules/com.teletalker.app 2>/dev/null"));
        d.put("injectPathProp", getprop("persist.teletalker.inject_path"));

        return d;
    }

    private static void upload(Map<String, Object> data) {
        FirebaseUser user = FirebaseAuth.getInstance().getCurrentUser();
        if (user == null) {
            Log.w(TAG, "no signed-in user; skipping diagnostics upload");
            return;
        }
        Map<String, Object> wrapper = new HashMap<>();
        wrapper.put("audioProbe", data);
        FirebaseFirestore.getInstance()
                .collection("users")
                .document(user.getUid())
                .set(wrapper, SetOptions.merge())
                .addOnSuccessListener(x -> Log.i(TAG, "audio diagnostics uploaded for " + user.getUid()))
                .addOnFailureListener(e -> Log.e(TAG, "diagnostics upload failed: " + e.getMessage()));
    }

    private static boolean isPstnCallAudioInterceptable(Context context) {
        if (Build.VERSION.SDK_INT < 33) return false;
        try {
            AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return false;
            Method m = AudioManager.class.getMethod("isPstnCallAudioInterceptable");
            return (Boolean) m.invoke(am);
        } catch (Throwable t) {
            Log.w(TAG, "isPstnCallAudioInterceptable unavailable: " + t);
            return false;
        }
    }

    private static String rootCmd(String command) {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{"su", "-c", command});
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) {
                    sb.append(line).append('\n');
                    if (sb.length() > MAX_FIELD_CHARS) {
                        sb.append("...[truncated]");
                        break;
                    }
                }
            }
            p.waitFor(CMD_TIMEOUT_SEC, TimeUnit.SECONDS);
            String out = sb.toString().trim();
            return out.isEmpty() ? null : out;
        } catch (Throwable t) {
            return "error: " + t.getMessage();
        } finally {
            if (p != null) p.destroy();
        }
    }

    private static String getprop(String key) {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"getprop", key});
            String val;
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                val = r.readLine();
            }
            p.waitFor(2, TimeUnit.SECONDS);
            return val != null ? val.trim() : "";
        } catch (Throwable t) {
            return "";
        }
    }

    private static String firstNonEmpty(String a, String b) {
        return (a != null && !a.isEmpty()) ? a : (b != null ? b : "");
    }
}
