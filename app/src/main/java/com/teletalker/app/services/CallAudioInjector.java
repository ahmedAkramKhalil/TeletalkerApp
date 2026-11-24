package com.teletalker.app.services;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public class CallAudioInjector {

    private static final String TAG = "CallAudioInjector";

    private static final String MODULE_DIR = "/data/adb/modules/com.teletalker.app";
    private static final String SCRIPTS_DIR = MODULE_DIR + "/scripts";
    private static final String INJECT_SCRIPT = SCRIPTS_DIR + "/inject_stream.sh";
    private static final String STREAM_PIPE = "/data/local/tmp/call_injector/audio_stream.pipe";

    private static final int SAMPLE_RATE = 16000;
    private static final int CHANNELS = 1;
    private static final int BITS_PER_SAMPLE = 16;

    private static final AtomicInteger instanceCounter = new AtomicInteger(0);
    private final int instanceId;
    private final String instanceTag;

    private final Context context;
    private final ExecutorService executor;
    private final Handler mainHandler;
    private final AtomicBoolean isInjecting = new AtomicBoolean(false);
    private final AtomicBoolean streamingModeActive = new AtomicBoolean(false);
    private final AtomicBoolean usingAudioTrackMode = new AtomicBoolean(false);

    private static final Object INJECTION_LOCK = new Object();
    private static volatile boolean globalInjectionRunning = false;
    private static Process streamingProcess = null;
    private static volatile FileOutputStream persistentPipeStream = null;
    private static volatile AudioTrack streamingAudioTrack = null;

    public interface InjectionCallback {
        void onInjectionStarted();
        void onInjectionCompleted(boolean success);
        void onInjectionError(String error);
        default void onInjectionProgress(String output) {}
        default void onStreamingStarted() {}
        default void onStreamingStopped() {}
    }

    public CallAudioInjector(Context context) {
        this.context = context;
        this.instanceId = instanceCounter.incrementAndGet();
        this.instanceTag = TAG + "-" + instanceId;

        this.executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "AudioInjector-" + instanceId);
            t.setDaemon(true);
            return t;
        });

        this.mainHandler = new Handler(Looper.getMainLooper());
        Log.i(instanceTag, "CallAudioInjector created");
    }

    public void startStreamingMode(InjectionCallback callback) {
        Log.d(instanceTag, "Starting streaming mode");

        executor.execute(() -> {
            synchronized (INJECTION_LOCK) {
                if (streamingModeActive.get()) {
                    Log.w(instanceTag, "Streaming mode already active");
                    if (callback != null) {
                        mainHandler.post(() -> callback.onInjectionError("Streaming mode already active"));
                    }
                    return;
                }

                // Deploy script if missing, then try script-based injection
                deployModuleIfNeeded();
                setupRootAudioRouting();

                boolean scriptStarted = tryStartScriptStreaming(callback);

                if (!scriptStarted) {
                    Log.w(instanceTag, "Script streaming failed, trying AudioTrack fallback");
                    boolean audioTrackStarted = tryStartAudioTrackStreaming(callback);

                    if (!audioTrackStarted) {
                        Log.e(instanceTag, "All streaming methods failed");
                        if (callback != null) {
                            mainHandler.post(() -> callback.onInjectionError("No injection method available"));
                        }
                    }
                }
            }
        });
    }

    private boolean tryStartScriptStreaming(InjectionCallback callback) {
        try {
            // Check via root (we may not have direct read access to /data/adb)
            Process check = Runtime.getRuntime().exec(new String[]{"su", "-c", "test -f " + INJECT_SCRIPT + " && echo OK"});
            BufferedReader checkReader = new BufferedReader(new InputStreamReader(check.getInputStream()));
            String checkResult = checkReader.readLine();
            check.waitFor(3, TimeUnit.SECONDS);
            if (!"OK".equals(checkResult)) {
                Log.w(instanceTag, "Script not found at " + INJECT_SCRIPT);
                return false;
            }

            String[] command = {"su", "-c", INJECT_SCRIPT + " stream"};
            Log.d(instanceTag, "Starting streaming process: " + String.join(" ", command));

            streamingProcess = Runtime.getRuntime().exec(command);

            Thread streamMonitor = new Thread(() -> {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(streamingProcess.getInputStream()));
                     BufferedReader errorReader = new BufferedReader(new InputStreamReader(streamingProcess.getErrorStream()))) {
                    String line;
                    while ((line = reader.readLine()) != null && streamingModeActive.get()) {
                        Log.d(instanceTag, "Stream output: " + line);
                        if (callback != null) {
                            final String out = line;
                            mainHandler.post(() -> callback.onInjectionProgress("OUT: " + out));
                        }
                    }
                    while ((line = errorReader.readLine()) != null && streamingModeActive.get()) {
                        Log.w(instanceTag, "Stream error: " + line);
                    }
                } catch (IOException e) {
                    Log.e(instanceTag, "Error reading stream output: " + e.getMessage());
                }
            }, "StreamMonitor-" + instanceId);
            streamMonitor.setDaemon(true);
            streamMonitor.start();

            Thread.sleep(1500);

            if (new File(STREAM_PIPE).exists()) {
                persistentPipeStream = new FileOutputStream(new File(STREAM_PIPE));
                streamingModeActive.set(true);
                globalInjectionRunning = true;
                usingAudioTrackMode.set(false);
                Log.d(instanceTag, "Script streaming started, pipe opened");
                InjectionDiagnostics.logStreamingStart("script_pipe", true, null);
                if (callback != null) {
                    mainHandler.post(() -> {
                        callback.onInjectionStarted();
                        callback.onStreamingStarted();
                    });
                }
                return true;
            } else {
                Log.w(instanceTag, "Pipe not created after script start");
                InjectionDiagnostics.logStreamingStart("script_pipe", false, "Pipe not created");
                if (streamingProcess != null) {
                    streamingProcess.destroyForcibly();
                    streamingProcess = null;
                }
                return false;
            }
        } catch (Exception e) {
            Log.e(instanceTag, "Script streaming failed: " + e.getMessage());
            if (streamingProcess != null) {
                streamingProcess.destroyForcibly();
                streamingProcess = null;
            }
            return false;
        }
    }

    private boolean tryStartAudioTrackStreaming(InjectionCallback callback) {
        try {
            int bufferSize = AudioTrack.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);

            if (bufferSize <= 0) {
                bufferSize = SAMPLE_RATE * 2;
            }

            AudioTrack track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setBufferSizeInBytes(bufferSize * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();

            if (track.getState() != AudioTrack.STATE_INITIALIZED) {
                Log.e(instanceTag, "AudioTrack failed to initialize");
                track.release();
                return false;
            }

            track.play();
            streamingAudioTrack = track;
            streamingModeActive.set(true);
            globalInjectionRunning = true;
            usingAudioTrackMode.set(true);

            Log.d(instanceTag, "AudioTrack streaming started (VOICE_COMMUNICATION fallback)");
            InjectionDiagnostics.logStreamingStart("audiotrack_fallback", true, null);
            if (callback != null) {
                mainHandler.post(() -> {
                    callback.onInjectionStarted();
                    callback.onStreamingStarted();
                });
            }
            return true;
        } catch (Exception e) {
            Log.e(instanceTag, "AudioTrack streaming failed: " + e.getMessage());
            InjectionDiagnostics.logStreamingStart("audiotrack_fallback", false, e.getMessage());
            return false;
        }
    }

    private void setupRootAudioRouting() {
        try {
            String pkg = context.getPackageName();
            String[] commands = {
                    "appops set " + pkg + " RECORD_AUDIO allow",
                    "appops set " + pkg + " PHONE_CALL_MICROPHONE allow",
                    "appops set " + pkg + " RECORD_AUDIO_OUTPUT allow",
                    "setenforce 0",
            };

            for (String cmd : commands) {
                try {
                    Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd});
                    p.waitFor(3, TimeUnit.SECONDS);
                } catch (Exception ignored) {}
            }

            // Try to set up incall music mixing via tinymix (for AudioTrack fallback)
            String[] mixerCommands = {
                    "tinymix 'Incall_Music Audio Mixer MultiMedia1' 1",
                    "tinymix 'Incall_Music_2 Audio Mixer MultiMedia1' 1",
                    "tinymix 'Voice Tx Mute' 0",
            };
            for (String cmd : mixerCommands) {
                try {
                    Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd});
                    p.waitFor(2, TimeUnit.SECONDS);
                } catch (Exception ignored) {}
            }

            Log.d(instanceTag, "Root audio routing configured");
        } catch (Exception e) {
            Log.w(instanceTag, "Root audio routing setup error: " + e.getMessage());
        }
    }

    private void deployModuleIfNeeded() {
        try {
            // Check if module is already deployed and up to date
            Process check = Runtime.getRuntime().exec(new String[]{"su", "-c",
                    "test -f " + MODULE_DIR + "/module.prop && test -f " + INJECT_SCRIPT + " && echo OK"});
            BufferedReader br = new BufferedReader(new InputStreamReader(check.getInputStream()));
            String result = br.readLine();
            check.waitFor(3, TimeUnit.SECONDS);
            if ("OK".equals(result)) {
                Log.d(instanceTag, "Magisk module already deployed");
                return;
            }

            Log.d(instanceTag, "Deploying full Magisk module to device");

            // Create full module directory structure
            String[] mkdirCmd = {"su", "-c",
                    "mkdir -p " + MODULE_DIR + " && " +
                    "mkdir -p " + SCRIPTS_DIR + " && " +
                    "chmod 755 " + MODULE_DIR + " && " +
                    "chmod 755 " + SCRIPTS_DIR};
            Process p = Runtime.getRuntime().exec(mkdirCmd);
            p.waitFor(5, TimeUnit.SECONDS);

            // Deploy all module files from assets
            String[][] moduleFiles = {
                    {"magisk_module/module.prop", MODULE_DIR + "/module.prop"},
                    {"magisk_module/service.sh", MODULE_DIR + "/service.sh"},
                    {"magisk_module/scripts/inject_stream.sh", INJECT_SCRIPT},
            };

            for (String[] filePair : moduleFiles) {
                deployAssetFile(filePair[0], filePair[1]);
            }

            // Make scripts executable
            String[] chmodCmd = {"su", "-c",
                    "chmod 755 " + MODULE_DIR + "/service.sh && " +
                    "chmod 755 " + INJECT_SCRIPT};
            p = Runtime.getRuntime().exec(chmodCmd);
            p.waitFor(3, TimeUnit.SECONDS);

            // Verify deployment
            Process verify = Runtime.getRuntime().exec(new String[]{"su", "-c",
                    "test -f " + MODULE_DIR + "/module.prop && " +
                    "test -f " + MODULE_DIR + "/service.sh && " +
                    "test -f " + INJECT_SCRIPT + " && echo OK"});
            BufferedReader vr = new BufferedReader(new InputStreamReader(verify.getInputStream()));
            String verifyResult = vr.readLine();
            verify.waitFor(3, TimeUnit.SECONDS);

            if ("OK".equals(verifyResult)) {
                Log.d(instanceTag, "Magisk module deployed successfully (module.prop + service.sh + inject_stream.sh)");
            } else {
                Log.w(instanceTag, "Magisk module deployment may be incomplete");
            }
        } catch (Exception e) {
            Log.e(instanceTag, "Module deployment error: " + e.getMessage());
        }
    }

    private void deployAssetFile(String assetPath, String destPath) {
        try {
            File temp = new File(context.getCacheDir(), "deploy_" + assetPath.replace("/", "_"));
            try (InputStream is = context.getAssets().open(assetPath);
                 FileOutputStream fos = new FileOutputStream(temp)) {
                byte[] buf = new byte[4096];
                int len;
                while ((len = is.read(buf)) != -1) {
                    fos.write(buf, 0, len);
                }
            }

            String[] copyCmd = {"su", "-c",
                    "cp '" + temp.getAbsolutePath() + "' '" + destPath + "'"};
            Process p = Runtime.getRuntime().exec(copyCmd);
            p.waitFor(5, TimeUnit.SECONDS);
            temp.delete();

            Log.d(instanceTag, "Deployed: " + assetPath + " -> " + destPath);
        } catch (Exception e) {
            Log.e(instanceTag, "Failed to deploy " + assetPath + ": " + e.getMessage());
        }
    }

    public void stopStreamingMode(InjectionCallback callback) {
        Log.d(instanceTag, "Stopping streaming mode");

        executor.execute(() -> {
            synchronized (INJECTION_LOCK) {
                try {
                    streamingModeActive.set(false);

                    // Close pipe stream
                    if (persistentPipeStream != null) {
                        try { persistentPipeStream.close(); }
                        catch (Exception e) { Log.w(instanceTag, "Error closing pipe: " + e.getMessage()); }
                        persistentPipeStream = null;
                    }

                    // Stop AudioTrack
                    if (streamingAudioTrack != null) {
                        try {
                            streamingAudioTrack.stop();
                            streamingAudioTrack.release();
                        } catch (Exception e) { Log.w(instanceTag, "Error stopping AudioTrack: " + e.getMessage()); }
                        streamingAudioTrack = null;
                    }

                    // Remove pipe to signal script to stop
                    if (new File(STREAM_PIPE).exists()) {
                        new File(STREAM_PIPE).delete();
                    }

                    // Stop streaming process
                    if (streamingProcess != null) {
                        streamingProcess.destroyForcibly();
                        try { streamingProcess.waitFor(5, TimeUnit.SECONDS); } catch (Exception ignored) {}
                        streamingProcess = null;
                    }

                    globalInjectionRunning = false;
                    usingAudioTrackMode.set(false);

                    Log.d(instanceTag, "Streaming mode stopped");
                    if (callback != null) {
                        mainHandler.post(() -> {
                            callback.onStreamingStopped();
                            callback.onInjectionCompleted(true);
                        });
                    }
                } catch (Exception e) {
                    Log.e(instanceTag, "Error stopping streaming: " + e.getMessage());
                    if (callback != null) {
                        mainHandler.post(() -> callback.onInjectionError("Error stopping: " + e.getMessage()));
                    }
                }
            }
        });
    }

    public void injectAudio16kMono(byte[] pcmData, InjectionCallback callback) {
        if (pcmData == null || pcmData.length == 0) {
            Log.w(instanceTag, "No audio data provided");
            if (callback != null) {
                mainHandler.post(() -> callback.onInjectionError("No audio data provided"));
            }
            return;
        }

        if (!streamingModeActive.get()) {
            Log.w(instanceTag, "Streaming mode not active");
            if (callback != null) {
                mainHandler.post(() -> callback.onInjectionError("Streaming mode not active"));
            }
            return;
        }

        executor.execute(() -> {
            try {
                boolean success;
                if (usingAudioTrackMode.get()) {
                    success = writeToAudioTrack(pcmData);
                } else {
                    success = writeToStreamPipe(pcmData);
                }

                if (success) {
                    if (callback != null) {
                        mainHandler.post(() -> callback.onInjectionCompleted(true));
                    }
                } else {
                    if (callback != null) {
                        mainHandler.post(() -> callback.onInjectionError("Write failed"));
                    }
                }
            } catch (Exception e) {
                Log.e(instanceTag, "Injection error: " + e.getMessage());
                if (callback != null) {
                    mainHandler.post(() -> callback.onInjectionError("Injection error: " + e.getMessage()));
                }
            }
        });
    }

    private boolean writeToStreamPipe(byte[] pcmData) {
        try {
            if (persistentPipeStream == null) {
                Log.e(instanceTag, "Pipe stream not open");
                return false;
            }
            synchronized (INJECTION_LOCK) {
                persistentPipeStream.write(pcmData);
                persistentPipeStream.flush();
            }
            Log.v(instanceTag, "Wrote " + pcmData.length + " bytes to pipe");
            return true;
        } catch (IOException e) {
            Log.e(instanceTag, "Pipe write error: " + e.getMessage());
            return false;
        }
    }

    private boolean writeToAudioTrack(byte[] pcmData) {
        try {
            if (streamingAudioTrack == null) {
                Log.e(instanceTag, "AudioTrack not initialized");
                return false;
            }
            int written = streamingAudioTrack.write(pcmData, 0, pcmData.length);
            Log.v(instanceTag, "Wrote " + written + "/" + pcmData.length + " bytes to AudioTrack");
            return written > 0;
        } catch (Exception e) {
            Log.e(instanceTag, "AudioTrack write error: " + e.getMessage());
            return false;
        }
    }

    public void injectAudio16kMonoFile(byte[] pcmData, InjectionCallback callback) {
        if (pcmData == null || pcmData.length == 0) {
            if (callback != null) {
                mainHandler.post(() -> callback.onInjectionError("No audio data"));
            }
            return;
        }
        executor.execute(() -> executeFileInjection(pcmData, callback));
    }

    private void executeFileInjection(byte[] pcmData, InjectionCallback callback) {
        File tempWav = null;
        try {
            if (callback != null) {
                mainHandler.post(callback::onInjectionStarted);
            }

            tempWav = createTempWavFile(pcmData);
            boolean success = executeInjectionScript(tempWav.getAbsolutePath(), callback);

            if (callback != null) {
                final boolean s = success;
                mainHandler.post(() -> callback.onInjectionCompleted(s));
            }
        } catch (Exception e) {
            Log.e(instanceTag, "File injection failed", e);
            if (callback != null) {
                mainHandler.post(() -> callback.onInjectionError("Injection failed: " + e.getMessage()));
            }
        } finally {
            if (tempWav != null && tempWav.exists()) {
                tempWav.delete();
            }
        }
    }

    private boolean executeInjectionScript(String audioFilePath, InjectionCallback callback) {
        try {
            deployModuleIfNeeded();
            String[] command = {"su", "-c",
                    INJECT_SCRIPT + " file '" + audioFilePath.replace("'", "'\"'\"'") + "'"};

            Process process = Runtime.getRuntime().exec(command);

            Thread outputReader = new Thread(() -> {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()));
                     BufferedReader errorReader = new BufferedReader(new InputStreamReader(process.getErrorStream()))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        Log.d(instanceTag, "Script: " + line);
                        if (callback != null) {
                            final String out = line;
                            mainHandler.post(() -> callback.onInjectionProgress(out));
                        }
                    }
                    while ((line = errorReader.readLine()) != null) {
                        Log.w(instanceTag, "Script err: " + line);
                    }
                } catch (IOException e) {
                    Log.e(instanceTag, "Script read error", e);
                }
            }, "ScriptReader-" + instanceId);
            outputReader.start();

            boolean finished = process.waitFor(30, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
                return false;
            }
            outputReader.join(3000);
            return process.exitValue() == 0;
        } catch (Exception e) {
            Log.e(instanceTag, "Script execution error", e);
            return false;
        }
    }

    private File createTempWavFile(byte[] pcmData) throws IOException {
        File tempFile = new File(context.getCacheDir(),
                "inject_" + instanceId + "_" + System.currentTimeMillis() + ".wav");
        int byteRate = SAMPLE_RATE * CHANNELS * BITS_PER_SAMPLE / 8;
        int blockAlign = CHANNELS * BITS_PER_SAMPLE / 8;
        int dataLength = pcmData.length;
        int chunkSize = 36 + dataLength;

        try (FileOutputStream out = new FileOutputStream(tempFile)) {
            out.write(new byte[]{
                    'R', 'I', 'F', 'F',
                    (byte) chunkSize, (byte) (chunkSize >> 8), (byte) (chunkSize >> 16), (byte) (chunkSize >> 24),
                    'W', 'A', 'V', 'E',
                    'f', 'm', 't', ' ',
                    16, 0, 0, 0,
                    1, 0,
                    (byte) CHANNELS, 0,
                    (byte) SAMPLE_RATE, (byte) (SAMPLE_RATE >> 8), (byte) (SAMPLE_RATE >> 16), (byte) (SAMPLE_RATE >> 24),
                    (byte) byteRate, (byte) (byteRate >> 8), (byte) (byteRate >> 16), (byte) (byteRate >> 24),
                    (byte) blockAlign, 0,
                    (byte) BITS_PER_SAMPLE, 0,
                    'd', 'a', 't', 'a',
                    (byte) dataLength, (byte) (dataLength >> 8), (byte) (dataLength >> 16), (byte) (dataLength >> 24)
            });
            out.write(pcmData);
            out.flush();
        }
        return tempFile;
    }

    private boolean isInCall() {
        try {
            AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return false;
            int mode = am.getMode();
            return (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION);
        } catch (Exception e) {
            return false;
        }
    }

    public void testInjectionSystem(InjectionCallback callback) {
        Log.i(instanceTag, "Testing injection system");
        executor.execute(() -> {
            try {
                if (callback != null) {
                    mainHandler.post(callback::onInjectionStarted);
                }

                deployModuleIfNeeded();
                String[] command = {"su", "-c", INJECT_SCRIPT + " test"};
                Process testProcess = Runtime.getRuntime().exec(command);

                StringBuilder fullOutput = new StringBuilder();
                BufferedReader reader = new BufferedReader(new InputStreamReader(testProcess.getInputStream()));
                String line;
                while ((line = reader.readLine()) != null) {
                    Log.i(instanceTag, "Test: " + line);
                    fullOutput.append(line).append("\n");
                    if (callback != null) {
                        final String out = line;
                        mainHandler.post(() -> callback.onInjectionProgress(out));
                    }
                }

                boolean success = testProcess.waitFor(15, TimeUnit.SECONDS) && testProcess.exitValue() == 0;

                // Send full diagnostics to Firebase
                InjectionDiagnostics.logTestResults(fullOutput.toString());
                if (callback != null) {
                    mainHandler.post(() -> callback.onInjectionCompleted(success));
                }
            } catch (Exception e) {
                Log.e(instanceTag, "Test failed", e);
                if (callback != null) {
                    mainHandler.post(() -> callback.onInjectionError("Test failed: " + e.getMessage()));
                }
            }
        });
    }

    public void testWithTone(int frequency, int durationMs, InjectionCallback callback) {
        byte[] toneData = generateTestTone(frequency, durationMs);
        if (streamingModeActive.get()) {
            injectAudio16kMono(toneData, callback);
        } else {
            injectAudio16kMonoFile(toneData, callback);
        }
    }

    private byte[] generateTestTone(double frequency, long durationMs) {
        int totalSamples = (int) ((SAMPLE_RATE * durationMs) / 1000);
        byte[] audioData = new byte[totalSamples * 2];
        for (int i = 0; i < totalSamples; i++) {
            double time = i / (double) SAMPLE_RATE;
            short sample = (short) (Math.sin(2 * Math.PI * frequency * time) * 8000);
            audioData[i * 2] = (byte) (sample & 0xFF);
            audioData[i * 2 + 1] = (byte) ((sample >> 8) & 0xFF);
        }
        return audioData;
    }

    public boolean isStreamingModeActive() {
        return streamingModeActive.get();
    }

    public boolean isUsingAudioTrackMode() {
        return usingAudioTrackMode.get();
    }

    public boolean isCurrentlyInjecting() {
        return isInjecting.get() || globalInjectionRunning;
    }

    public String getStatus() {
        if (streamingModeActive.get()) {
            String mode = usingAudioTrackMode.get() ? "AUDIOTRACK" : "PIPE";
            return String.format("Instance %d: STREAMING_%s", instanceId, mode);
        }
        return String.format("Instance %d: %s", instanceId, isInjecting.get() ? "INJECTING" : "IDLE");
    }

    public void cleanup() {
        Log.i(instanceTag, "Cleaning up CallAudioInjector");
        if (streamingModeActive.get()) {
            stopStreamingMode(null);
        }
        if (executor != null && !executor.isShutdown()) {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException e) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        Log.i(instanceTag, "Cleanup completed");
    }
}
