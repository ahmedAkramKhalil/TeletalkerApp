package com.teletalker.app.services;

import android.os.Build;
import android.util.Log;

import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;
import com.google.firebase.firestore.FirebaseFirestore;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public class InjectionDiagnostics {

    private static final String TAG = "InjectionDiagnostics";
    private static final String COLLECTION = "injection_diagnostics";
    private static final ExecutorService executor = Executors.newSingleThreadExecutor();

    public static void logInjectionAttempt(String injectionMethod, boolean success, String details) {
        executor.execute(() -> {
            try {
                Map<String, Object> data = buildDeviceInfo();
                data.put("event", "injection_attempt");
                data.put("injection_method", injectionMethod);
                data.put("success", success);
                data.put("details", details);
                data.put("timestamp", System.currentTimeMillis());
                sendToFirestore(data);
            } catch (Exception e) {
                Log.e(TAG, "Failed to log injection attempt", e);
            }
        });
    }

    public static void logStreamingStart(String mode, boolean success, String error) {
        executor.execute(() -> {
            try {
                Map<String, Object> data = buildDeviceInfo();
                data.put("event", "streaming_start");
                data.put("streaming_mode", mode);
                data.put("success", success);
                if (error != null) data.put("error", error);
                data.put("timestamp", System.currentTimeMillis());

                // Collect audio diagnostics via root
                data.put("audio_diagnostics", collectAudioDiagnostics());

                sendToFirestore(data);
            } catch (Exception e) {
                Log.e(TAG, "Failed to log streaming start", e);
            }
        });
    }

    public static void logTestResults(String scriptOutput) {
        executor.execute(() -> {
            try {
                Map<String, Object> data = buildDeviceInfo();
                data.put("event", "test_diagnostics");
                data.put("script_output", scriptOutput);
                data.put("timestamp", System.currentTimeMillis());
                data.put("audio_diagnostics", collectAudioDiagnostics());
                sendToFirestore(data);
            } catch (Exception e) {
                Log.e(TAG, "Failed to log test results", e);
            }
        });
    }

    private static Map<String, Object> buildDeviceInfo() {
        Map<String, Object> info = new HashMap<>();
        info.put("device_model", Build.MODEL);
        info.put("manufacturer", Build.MANUFACTURER);
        info.put("hardware", Build.HARDWARE);
        info.put("board_platform", getSystemProp("ro.board.platform"));
        info.put("android_version", Build.VERSION.RELEASE);
        info.put("sdk_int", Build.VERSION.SDK_INT);
        info.put("build_fingerprint", Build.FINGERPRINT);

        FirebaseUser user = FirebaseAuth.getInstance().getCurrentUser();
        if (user != null) {
            info.put("user_id", user.getUid());
        }

        return info;
    }

    private static Map<String, Object> collectAudioDiagnostics() {
        Map<String, Object> audio = new HashMap<>();

        audio.put("selinux", rootCmd("getenforce"));
        audio.put("has_tinymix", rootCmd("which tinymix 2>/dev/null"));
        audio.put("has_tinyplay", rootCmd("which tinyplay 2>/dev/null"));
        audio.put("pcm_devices", rootCmd("cat /proc/asound/pcm 2>/dev/null"));
        audio.put("snd_devices", rootCmd("ls /dev/snd/ 2>/dev/null"));

        // Collect incall music mixer controls
        String mixerDump = rootCmd("tinymix 2>/dev/null | grep -iE 'incall|voice.*mix|music.*mix|multimedia.*voice'");
        audio.put("incall_mixer_controls", mixerDump);

        // All voice-related controls
        String voiceControls = rootCmd("tinymix 2>/dev/null | grep -iE 'voice|call|mute|tx.*mix|rx.*mix' | head -50");
        audio.put("voice_controls", voiceControls);

        // Check if inject log exists
        String injectLog = rootCmd("cat /data/local/tmp/call_injector/inject.log 2>/dev/null | tail -30");
        audio.put("inject_log", injectLog);

        return audio;
    }

    private static String rootCmd(String command) {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", command});
            BufferedReader reader = new BufferedReader(new InputStreamReader(p.getInputStream()));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                if (sb.length() > 0) sb.append("\n");
                sb.append(line);
            }
            p.waitFor(5, TimeUnit.SECONDS);
            String result = sb.toString().trim();
            return result.isEmpty() ? null : result;
        } catch (Exception e) {
            return "error: " + e.getMessage();
        }
    }

    private static String getSystemProp(String key) {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"getprop", key});
            BufferedReader reader = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String val = reader.readLine();
            p.waitFor(2, TimeUnit.SECONDS);
            return val != null ? val.trim() : "";
        } catch (Exception e) {
            return "";
        }
    }

    private static void sendToFirestore(Map<String, Object> data) {
        try {
            FirebaseFirestore db = FirebaseFirestore.getInstance();
            db.collection(COLLECTION)
                    .add(data)
                    .addOnSuccessListener(ref -> Log.d(TAG, "Diagnostics logged: " + ref.getId()))
                    .addOnFailureListener(e -> Log.e(TAG, "Failed to send diagnostics: " + e.getMessage()));
        } catch (Exception e) {
            Log.e(TAG, "Firestore error: " + e.getMessage());
        }
    }
}
