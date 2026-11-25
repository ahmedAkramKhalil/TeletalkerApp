package com.teletalker.app.services;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;
import android.util.Log;

import java.lang.reflect.Method;

/**
 * Android 13+ platform uplink-injection strategy.
 *
 * Uses the AOSP APIs added in Android 13 for injecting audio into a PSTN (SIM)
 * call uplink:
 *   AudioManager#isPstnCallAudioInterceptable()
 *   AudioManager#getCallUplinkInjectionAudioTrack(AudioFormat)
 *
 * Both are @SystemApi requiring android.permission.CALL_AUDIO_INTERCEPTION
 * (signature|privileged), which we hold as a Magisk priv-app. Called by
 * reflection because the app compiles against the public SDK.
 *
 * This is one strategy in the comprehensive injector. It only works where the
 * vendor audio HAL implements call interception; on devices that don't (many
 * Samsung One UI builds), isInterceptable() returns false and the caller falls
 * back to the tinyalsa Incall_Music path. Unlike that path it needs no legacy
 * mixer control names, so it is tried where those names are absent.
 *
 * API <= 32 is never handled here (the Android 12 tinyalsa path is used).
 */
public final class Android14UplinkInjector {
    private static final String TAG = "Android14UplinkInjector";

    private final AudioManager audioManager;
    private AudioTrack track;

    public Android14UplinkInjector(Context context) {
        this.audioManager = (AudioManager) context.getApplicationContext()
                .getSystemService(Context.AUDIO_SERVICE);
    }

    /** Whether the platform reports this PSTN call as interceptable right now. */
    public boolean isInterceptable() {
        if (Build.VERSION.SDK_INT < 33 || audioManager == null) return false;
        try {
            Method m = AudioManager.class.getMethod("isPstnCallAudioInterceptable");
            Object r = m.invoke(audioManager);
            return r instanceof Boolean && (Boolean) r;
        } catch (Throwable t) {
            Log.w(TAG, "isPstnCallAudioInterceptable unavailable: " + t);
            return false;
        }
    }

    /**
     * Opens the uplink injection track. Must be called while the SIM call is
     * active (audio mode IN_CALL); the platform refuses otherwise.
     *
     * @return true if the track is open and ready for {@link #write(byte[])}.
     */
    public synchronized boolean open(int sampleRate) {
        if (track != null) return true;
        if (Build.VERSION.SDK_INT < 33 || audioManager == null) return false;
        if (!isInterceptable()) {
            Log.i(TAG, "call not interceptable on this device; skipping platform uplink");
            return false;
        }
        try {
            AudioFormat format = new AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build();
            Method m = AudioManager.class.getMethod("getCallUplinkInjectionAudioTrack", AudioFormat.class);
            AudioTrack t = (AudioTrack) m.invoke(audioManager, format);
            if (t == null || t.getState() != AudioTrack.STATE_INITIALIZED) {
                Log.e(TAG, "uplink track not initialized");
                if (t != null) t.release();
                return false;
            }
            t.play();
            track = t;
            Log.i(TAG, "platform uplink track open @" + sampleRate + "Hz");
            return true;
        } catch (java.lang.reflect.InvocationTargetException e) {
            Log.e(TAG, "getCallUplinkInjectionAudioTrack refused: " + e.getTargetException());
            return false;
        } catch (Throwable t) {
            Log.e(TAG, "platform uplink unavailable: " + t);
            return false;
        }
    }

    public synchronized boolean isOpen() {
        return track != null;
    }

    /** Blocking write of 16-bit little-endian PCM. */
    public boolean write(byte[] pcm) {
        AudioTrack t;
        synchronized (this) {
            t = track;
        }
        if (t == null) return false;
        int off = 0;
        while (off < pcm.length) {
            int n = t.write(pcm, off, pcm.length - off);
            if (n < 0) {
                Log.e(TAG, "AudioTrack.write error " + n);
                return false;
            }
            off += n;
        }
        return true;
    }

    public synchronized void close() {
        if (track == null) return;
        try {
            track.stop();
        } catch (Throwable ignored) {
        }
        track.release();
        track = null;
        Log.i(TAG, "platform uplink track closed");
    }
}
