package com.teletalker.app.services;

import android.content.Context;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * CallAudioInjector with Streaming Mode Support
 *
 * Uses streaming mode to avoid gaps between audio chunks
 */
public class CallAudioInjector {

    private static final String TAG = "CallAudioInjector";

    // Script paths — unified with AudioStreamInjector/CallDetector and the FIFO
    // location. The module copies all scripts/*.sh into this dir at boot
    // (customize.sh + service.sh), so they are always present here.
    private static final String SCRIPTS_DIR = "/data/local/tmp/call_injector";
    private static final String INJECT_SCRIPT = SCRIPTS_DIR + "/inject_stream.sh";

    // Streaming pipe path (must match script)
    private static final String STREAM_PIPE = "/data/local/tmp/call_injector/audio_stream.pipe";

    // Audio configuration
    private static final int SAMPLE_RATE = 16000;
    private static final int CHANNELS = 1;
    private static final int BITS_PER_SAMPLE = 16;

    // Instance management
    private static final AtomicInteger instanceCounter = new AtomicInteger(0);
    private final int instanceId;
    private final String instanceTag;

    // Threading and state
    private final Context context;
    private final ExecutorService executor;
    private final Handler mainHandler;
    private final AtomicBoolean isInjecting = new AtomicBoolean(false);
    private final AtomicBoolean streamingModeActive = new AtomicBoolean(false);

    // Remote injection telemetry (read by InjectionDiagnostics, uploaded to
    // Firestore). Counts real PCM pushed into the uplink FIFO during a call, so
    // we can tell from here whether the app actually fed the pipe even though the
    // device is remote and unreachable by logcat. Reset each call.
    public static final AtomicLong pipeBytesWritten = new AtomicLong(0);
    public static final AtomicLong pipeWriteCount = new AtomicLong(0);
    public static final AtomicLong pipeWriteFailures = new AtomicLong(0);
    public static final AtomicLong testToneBytesPlayed = new AtomicLong(0);

    // Automatic isolation test: on every call, once the uplink FIFO reader is
    // ready, inject a short 1 kHz tone BEFORE the AI connects. If the far end
    // hears the beep, the injection path + Incall_Music mixer route reach the
    // uplink and any later silence is an upstream timing/AI issue; if not, the
    // mixer route itself does not reach the Tx path on this device.
    // Disabled for the production build now that direct uplink injection is
    // confirmed working on the client's A52s. Flip to true to re-run the
    // far-end beep isolation test on a new device.
    private static final boolean TEST_TONE_ON_START = false;
    private static final int TEST_TONE_HZ = 1000;
    private static final int TEST_TONE_MS = 2000;

    // Android 13+ platform uplink-injection strategy (tried as a fallback on API 33+
    // when the tinyalsa Incall_Music pipe does not start). "tinyalsa_fifo" is the
    // Android 12 path and the primary path everywhere; "platform_uplink" is the
    // AOSP getCallUplinkInjectionAudioTrack path. injectAudio16kMono routes to the
    // active strategy. API <= 32 always uses tinyalsa_fifo, unchanged.
    private final Android14UplinkInjector uplinkInjector;
    private volatile String activeStrategy = "none";

    // Persistent writer to the uplink FIFO. Opened once on the first audio chunk
    // of a call and kept open, so tinyplay reads one continuous stream and
    // configures ALSA only once — gapless playback instead of a per-chunk
    // open/close that made tinyplay restart (the cause of choppiness/delay).
    // Closed in stopStreamingMode; dropped on write error so the next chunk
    // re-opens and re-syncs with the reader.
    private volatile FileOutputStream pipeStream = null;

    // Global synchronization
    private static final Object INJECTION_LOCK = new Object();
    private static volatile boolean globalInjectionRunning = false;
    private static Process streamingProcess = null;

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
        this.uplinkInjector = new Android14UplinkInjector(context);

        Log.i(instanceTag, "CallAudioInjector with streaming mode created");
    }

    /**
     * Start streaming mode - creates persistent pipe for continuous injection
     */
    public void startStreamingMode(InjectionCallback callback) {
        Log.d(instanceTag, "Starting streaming mode");

        executor.execute(() -> {
            synchronized (INJECTION_LOCK) {
                if (streamingModeActive.get() || streamingProcess != null) {
                    Log.w(instanceTag, "Streaming mode already active");
                    if (callback != null) {
                        mainHandler.post(() -> callback.onInjectionError("Streaming mode already active"));
                    }
                    return;
                }

                try {
                    // Start streaming script
                    String[] command = {"su", "-c", INJECT_SCRIPT + " stream"};

                    Log.d(instanceTag, "Starting streaming process: " + String.join(" ", command));

                    streamingProcess = Runtime.getRuntime().exec(command);
                    streamingModeActive.set(true);
                    globalInjectionRunning = true;

                    // Fresh telemetry for this call
                    pipeBytesWritten.set(0);
                    pipeWriteCount.set(0);
                    pipeWriteFailures.set(0);
                    testToneBytesPlayed.set(0);

                    // Ensure no stale FIFO writer from a previous call
                    closePipeStream();

                    // Monitor streaming process
                    Thread streamMonitor = new Thread(() -> {
                        try (BufferedReader reader = new BufferedReader(new InputStreamReader(streamingProcess.getInputStream()));
                             BufferedReader errorReader = new BufferedReader(new InputStreamReader(streamingProcess.getErrorStream()))) {

                            String line;

                            // Read stdout
                            while ((line = reader.readLine()) != null && streamingModeActive.get()) {
                                final String outputLine = line;
                                Log.d(instanceTag, "Stream output: " + outputLine);

                                if (callback != null) {
                                    mainHandler.post(() -> callback.onInjectionProgress("OUT: " + outputLine));
                                }
                            }

                            // Read stderr
                            while ((line = errorReader.readLine()) != null && streamingModeActive.get()) {
                                final String errorLine = line;
                                Log.w(instanceTag, "Stream error: " + errorLine);

                                if (callback != null) {
                                    mainHandler.post(() -> callback.onInjectionProgress("ERR: " + errorLine));
                                }
                            }

                        } catch (IOException e) {
                            Log.e(instanceTag, "Error reading streaming process output: " + e.getMessage());
                        }
                    }, "StreamMonitor-" + instanceId);

                    streamMonitor.setDaemon(true);
                    streamMonitor.start();

                    // Wait a bit for pipe to be created
                    Thread.sleep(1000);

                    // Check if pipe was created
                    if (new File(STREAM_PIPE).exists()) {
                        activeStrategy = "tinyalsa_fifo";
                        Log.d(instanceTag, "Streaming mode started successfully (tinyalsa_fifo)");
                        InjectionDiagnostics.logActiveStrategy(context, "tinyalsa_fifo", "Incall_Music FIFO pipe ready");
                        if (callback != null) {
                            mainHandler.post(() -> {
                                callback.onInjectionStarted();
                                callback.onStreamingStarted();
                            });
                        }

                        // Isolation test: beep the far end now, before the AI
                        // connects. The reader is blocked waiting on the FIFO, so
                        // this plays straight into the uplink.
                        if (TEST_TONE_ON_START) {
                            injectStartupTestTone();
                        }
                    } else {
                        throw new IOException("Stream pipe was not created");
                    }

                } catch (Exception e) {
                    Log.e(instanceTag, "tinyalsa streaming failed: " + e.getMessage());

                    if (streamingProcess != null) {
                        streamingProcess.destroyForcibly();
                        streamingProcess = null;
                    }

                    // Comprehensive fallback: on Android 13+ try the platform
                    // getCallUplinkInjectionAudioTrack path before giving up. This
                    // covers modern Qualcomm/Samsung HALs where the legacy
                    // Incall_Music mixer no longer exists. API <= 32 never reaches here
                    // with a usable strategy and keeps the tinyalsa behaviour.
                    boolean platformStarted = false;
                    if (Build.VERSION.SDK_INT >= 33) {
                        platformStarted = uplinkInjector.open(SAMPLE_RATE);
                    }

                    if (platformStarted) {
                        activeStrategy = "platform_uplink";
                        streamingModeActive.set(true);
                        globalInjectionRunning = true;
                        Log.d(instanceTag, "Streaming mode started via platform_uplink fallback");
                        InjectionDiagnostics.logActiveStrategy(context, "platform_uplink",
                                "getCallUplinkInjectionAudioTrack opened after tinyalsa failed");
                        if (callback != null) {
                            mainHandler.post(() -> {
                                callback.onInjectionStarted();
                                callback.onStreamingStarted();
                            });
                        }
                    } else {
                        streamingModeActive.set(false);
                        globalInjectionRunning = false;
                        activeStrategy = "none";
                        InjectionDiagnostics.logActiveStrategy(context, "none",
                                "tinyalsa failed and platform uplink unavailable: " + e.getMessage());
                        if (callback != null) {
                            mainHandler.post(() -> callback.onInjectionError("Failed to start streaming: " + e.getMessage()));
                        }
                    }
                }
            }
        });
    }

    /**
     * Stop streaming mode
     */
    public void stopStreamingMode(InjectionCallback callback) {
        Log.d(instanceTag, "Stopping streaming mode");

        executor.execute(() -> {
            synchronized (INJECTION_LOCK) {
                try {
                    streamingModeActive.set(false);

                    // Close the persistent FIFO writer so tinyplay sees EOF
                    closePipeStream();

                    // Close platform uplink track if it was the active strategy
                    uplinkInjector.close();

                    // Remove pipe to signal script to stop
                    if (new File(STREAM_PIPE).exists()) {
                        new File(STREAM_PIPE).delete();
                    }

                    // Stop streaming process
                    if (streamingProcess != null) {
                        streamingProcess.destroyForcibly();
                        streamingProcess.waitFor(5, TimeUnit.SECONDS);
                        streamingProcess = null;
                    }

                    globalInjectionRunning = false;
                    activeStrategy = "none";

                    Log.d(instanceTag, "Streaming mode stopped");

                    // Upload per-call injection telemetry so we can see remotely
                    // whether the app fed the uplink FIFO (AI bytes) and whether
                    // the startup test tone was pushed.
                    InjectionDiagnostics.logInjectionStats(context,
                            pipeBytesWritten.get(), pipeWriteCount.get(),
                            pipeWriteFailures.get(), testToneBytesPlayed.get());

                    if (callback != null) {
                        mainHandler.post(() -> {
                            callback.onStreamingStopped();
                            callback.onInjectionCompleted(true);
                        });
                    }

                } catch (Exception e) {
                    Log.e(instanceTag, "Error stopping streaming mode: " + e.getMessage());

                    if (callback != null) {
                        mainHandler.post(() -> callback.onInjectionError("Error stopping streaming: " + e.getMessage()));
                    }
                }
            }
        });
    }

    /**
     * Inject audio data using streaming mode
     */
    public void injectAudio16kMono(byte[] pcmData, InjectionCallback callback) {
        if (pcmData == null || pcmData.length == 0) {
            Log.w(instanceTag, "No audio data provided");
            if (callback != null) {
                mainHandler.post(() -> callback.onInjectionError("No audio data provided"));
            }
            return;
        }

        if (!streamingModeActive.get()) {
            Log.w(instanceTag, "Streaming mode not active, cannot inject audio");
            if (callback != null) {
                mainHandler.post(() -> callback.onInjectionError("Streaming mode not active"));
            }
            return;
        }

        Log.d(instanceTag, "Injecting audio to stream: " + pcmData.length + " bytes");

        executor.execute(() -> {
            try {
                // Route to the active strategy: platform uplink AudioTrack on API 33+
                // when it won, otherwise the tinyalsa FIFO pipe (Android 12 path).
                boolean success;
                if ("platform_uplink".equals(activeStrategy)) {
                    success = uplinkInjector.write(pcmData);
                } else {
                    success = writeToStreamPipe(pcmData);
                }

                if (success) {
                    Log.d(instanceTag, "Audio written to stream successfully");
                    if (callback != null) {
                        mainHandler.post(() -> callback.onInjectionCompleted(true));
                    }
                } else {
                    Log.e(instanceTag, "Failed to write audio to stream");
                    if (callback != null) {
                        mainHandler.post(() -> callback.onInjectionError("Failed to write to stream"));
                    }
                }

            } catch (Exception e) {
                Log.e(instanceTag, "Error injecting audio: " + e.getMessage());
                if (callback != null) {
                    mainHandler.post(() -> callback.onInjectionError("Injection error: " + e.getMessage()));
                }
            }
        });
    }

    /**
     * Write PCM data directly to the streaming pipe
     */
    private boolean writeToStreamPipe(byte[] pcmData) {
        try {
            File pipeFile = new File(STREAM_PIPE);

            if (!pipeFile.exists()) {
                Log.e(instanceTag, "Stream pipe does not exist: " + STREAM_PIPE);
                return false;
            }

            // Open the FIFO once and keep it open for the whole call, so tinyplay
            // reads a single continuous stream (gapless). The open() blocks until
            // the reader (inject_stream.sh/tinyplay) is attached, which it is by
            // the time audio flows.
            FileOutputStream out = pipeStream;
            if (out == null) {
                out = new FileOutputStream(pipeFile);
                pipeStream = out;
                Log.d(instanceTag, "Opened persistent uplink FIFO stream");
            }

            try {
                out.write(pcmData);
                out.flush();

                pipeBytesWritten.addAndGet(pcmData.length);
                pipeWriteCount.incrementAndGet();
                Log.v(instanceTag, "Wrote " + pcmData.length + " bytes to stream pipe");
                return true;

            } catch (IOException e) {
                // Reader went away (broken pipe) — drop the stream so the next
                // chunk re-opens and re-syncs with the reader loop.
                pipeWriteFailures.incrementAndGet();
                Log.e(instanceTag, "Error writing to pipe: " + e.getMessage());
                try { out.close(); } catch (IOException ignored) {}
                pipeStream = null;
                return false;
            }

        } catch (Exception e) {
            pipeStream = null;
            Log.e(instanceTag, "Error accessing stream pipe: " + e.getMessage());
            return false;
        }
    }

    /** Close the persistent uplink FIFO writer, if open. */
    private void closePipeStream() {
        FileOutputStream out = pipeStream;
        pipeStream = null;
        if (out != null) {
            try { out.close(); } catch (IOException ignored) {}
        }
    }

    /**
     * Alternative: inject using temporary file (fallback method)
     */
    public void injectAudio16kMonoFile(byte[] pcmData, InjectionCallback callback) {
        if (pcmData == null || pcmData.length == 0) {
            Log.w(instanceTag, "No audio data provided");
            if (callback != null) {
                mainHandler.post(() -> callback.onInjectionError("No audio data provided"));
            }
            return;
        }

        Log.d(instanceTag, "Using file-based injection: " + pcmData.length + " bytes");

        executor.execute(() -> executeFileInjection(pcmData, callback));
    }

    private void executeFileInjection(byte[] pcmData, InjectionCallback callback) {
        File tempWav = null;

        try {
            // Validate call state
            if (!isInCall()) {
                throw new IllegalStateException("No active call detected");
            }

            if (callback != null) {
                mainHandler.post(callback::onInjectionStarted);
            }

            // Create temporary WAV file
            tempWav = createTempWavFile(pcmData);
            Log.d(instanceTag, "Created temp WAV: " + tempWav.getAbsolutePath() + " (" + tempWav.length() + " bytes)");

            // Execute injection using script
            boolean success = executeInjectionScript(tempWav.getAbsolutePath(), callback);

            Log.d(instanceTag, "File injection completed: " + (success ? "SUCCESS" : "FAILED"));

            if (callback != null) {
                final boolean finalSuccess = success;
                mainHandler.post(() -> callback.onInjectionCompleted(finalSuccess));
            }

        } catch (Exception e) {
            Log.e(instanceTag, "File injection failed", e);
            if (callback != null) {
                mainHandler.post(() -> callback.onInjectionError("Injection failed: " + e.getMessage()));
            }
        } finally {
            // Cleanup
            if (tempWav != null && tempWav.exists()) {
                boolean deleted = tempWav.delete();
                Log.d(instanceTag, "Temp file cleanup: " + deleted);
            }
        }
    }

    private boolean executeInjectionScript(String audioFilePath, InjectionCallback callback) {
        try {
            String[] command = {
                    "su", "-c",
                    INJECT_SCRIPT + " file '" + audioFilePath.replace("'", "'\"'\"'") + "'"
            };

            Log.d(instanceTag, "Executing: " + String.join(" ", command));

            Process process = Runtime.getRuntime().exec(command);

            // Monitor output
            StringBuilder output = new StringBuilder();
            Thread outputReader = new Thread(() -> {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()));
                     BufferedReader errorReader = new BufferedReader(new InputStreamReader(process.getErrorStream()))) {

                    String line;

                    while ((line = reader.readLine()) != null) {
                        output.append("OUT: ").append(line).append("\n");
                        Log.d(instanceTag, "Script output: " + line);

                        if (callback != null) {
                            final String outputLine = line;
                            mainHandler.post(() -> callback.onInjectionProgress("OUT: " + outputLine));
                        }
                    }

                    while ((line = errorReader.readLine()) != null) {
                        output.append("ERR: ").append(line).append("\n");
                        Log.w(instanceTag, "Script error: " + line);

                        if (callback != null) {
                            final String errorLine = line;
                            mainHandler.post(() -> callback.onInjectionProgress("ERR: " + errorLine));
                        }
                    }

                } catch (IOException e) {
                    Log.e(instanceTag, "Error reading script output", e);
                }
            }, "ScriptReader-" + instanceId);

            outputReader.start();

            boolean finished = process.waitFor(30, TimeUnit.SECONDS);

            if (!finished) {
                Log.w(instanceTag, "Script timeout, force killing");
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
                return false;
            }

            outputReader.join(3000);

            int exitCode = process.exitValue();
            Log.d(instanceTag, "Script exit code: " + exitCode);

            return exitCode == 0;

        } catch (Exception e) {
            Log.e(instanceTag, "Script execution error", e);
            return false;
        }
    }

    private File createTempWavFile(byte[] pcmData) throws IOException {
        String fileName = "inject_" + instanceId + "_" + System.currentTimeMillis() + ".wav";
        File tempFile = new File(context.getCacheDir(), fileName);

        writeWavFile(pcmData, CHANNELS, SAMPLE_RATE, BITS_PER_SAMPLE, tempFile);

        return tempFile;
    }

    private void writeWavFile(byte[] pcmData, int numChannels, int sampleRate, int bitsPerSample, File wavFile) throws IOException {
        int byteRate = sampleRate * numChannels * bitsPerSample / 8;
        int blockAlign = numChannels * bitsPerSample / 8;
        int dataLength = pcmData.length;
        int chunkSize = 36 + dataLength;

        try (FileOutputStream out = new FileOutputStream(wavFile)) {
            out.write(new byte[] {
                    'R','I','F','F',
                    (byte) chunkSize, (byte)(chunkSize >> 8), (byte)(chunkSize >> 16), (byte)(chunkSize >> 24),
                    'W','A','V','E',
                    'f','m','t',' ',
                    16,0,0,0,
                    1,0,
                    (byte) numChannels, 0,
                    (byte) sampleRate, (byte)(sampleRate >> 8), (byte)(sampleRate >> 16), (byte)(sampleRate >> 24),
                    (byte) byteRate, (byte)(byteRate >> 8), (byte)(byteRate >> 16), (byte)(byteRate >> 24),
                    (byte) blockAlign, 0,
                    (byte) bitsPerSample, 0,
                    'd','a','t','a',
                    (byte) dataLength, (byte)(dataLength >> 8), (byte)(dataLength >> 16), (byte)(dataLength >> 24)
            });

            out.write(pcmData);
            out.flush();
        }
    }

    private boolean isInCall() {
        try {
            AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return false;

            int mode = am.getMode();
            return (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION);
        } catch (Exception e) {
            Log.e(instanceTag, "Error checking call state", e);
            return false;
        }
    }

    // Test methods
    public void testInjectionSystem(InjectionCallback callback) {
        Log.i(instanceTag, "Testing injection system");

        executor.execute(() -> {
            try {
                if (callback != null) {
                    mainHandler.post(callback::onInjectionStarted);
                }

                String[] command = {"su", "-c", SCRIPTS_DIR + "/test_injection.sh"};
                Process testProcess = Runtime.getRuntime().exec(command);

                int result = testProcess.waitFor();
                boolean success = result == 0;

                Log.i(instanceTag, "Test completed: " + (success ? "SUCCESS" : "FAILED"));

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

    /**
     * Fire a short tone straight into the uplink FIFO as soon as the reader is
     * ready, before the AI connects. Counted separately (testToneBytesPlayed) so
     * the far-end-beep test is independent of the AI audio byte counts.
     */
    private void injectStartupTestTone() {
        executor.execute(() -> {
            try {
                File pipeFile = new File(STREAM_PIPE);
                if (!pipeFile.exists()) {
                    Log.w(instanceTag, "Startup test tone skipped: pipe missing");
                    return;
                }
                byte[] tone = generateTestTone(TEST_TONE_HZ, TEST_TONE_MS);
                Log.i(instanceTag, "Injecting startup test tone: " + tone.length
                        + " bytes @ " + TEST_TONE_HZ + "Hz");
                try (FileOutputStream out = new FileOutputStream(pipeFile)) {
                    out.write(tone);
                    out.flush();
                    testToneBytesPlayed.addAndGet(tone.length);
                }
            } catch (Exception e) {
                Log.e(instanceTag, "Startup test tone failed: " + e.getMessage());
            }
        });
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

    public boolean isCurrentlyInjecting() {
        return isInjecting.get() || globalInjectionRunning;
    }

    public String getStatus() {
        if (streamingModeActive.get()) {
            return String.format("Instance %d: STREAMING_ACTIVE", instanceId);
        } else {
            return String.format("Instance %d: %s",
                    instanceId,
                    isInjecting.get() ? "INJECTING" : "IDLE");
        }
    }

    public void cleanup() {
        Log.i(instanceTag, "Cleaning up CallAudioInjector");

        // Stop streaming mode if active
        if (streamingModeActive.get()) {
            stopStreamingMode(null);
        }

        if (executor != null && !executor.isShutdown()) {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                    Log.w(instanceTag, "Executor did not terminate, forcing shutdown");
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