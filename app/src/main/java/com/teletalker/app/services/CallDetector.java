package com.teletalker.app.services;

import static com.teletalker.app.utils.PreferencesManager.PREF_INJECTION_ENABLED;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.ContactsContract;
import android.telecom.Call;
import android.telecom.InCallService;
import android.telecom.TelecomManager;
import android.telecom.VideoProfile;
import android.telephony.TelephonyManager;
import android.util.Log;
import android.widget.Toast;

import androidx.annotation.RequiresApi;
import androidx.annotation.RequiresPermission;
import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;

import com.teletalker.app.R;
import com.teletalker.app.features.home.HomeActivity;
import com.teletalker.app.features.home.fragments.callhistory.data.data_sources.local.database.CallDatabase;
import com.teletalker.app.features.home.fragments.callhistory.data.models.CallEntity;
import com.teletalker.app.network.FirebaseFunctionsManager;
import com.teletalker.app.network.UserBalance;
import com.teletalker.app.services.ai.AICallRecorderRefactored;
import com.teletalker.app.services.ai.CallRecorder;
import com.teletalker.app.utils.MinutesTracker;
import com.teletalker.app.utils.PreferencesManager;
import com.teletalker.app.utils.ScheduledCallHelper;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Enhanced CallDetector with Complete AI Integration and Audio Injection Support
 * Now uses AICallRecorder for real-time AI conversation with audio injection
 */
public class CallDetector extends InCallService {
    private static final String TAG = "TeleTalkerAIInCallService";
    private static final String CHANNEL_ID = "teletalker_ai_call_service";
    // Foreground-service type required on Android 10+ (enforced on Android 14/API 34).
    // This InCallService records call audio, so it runs as a microphone FGS.
    // Foreground-service type is chosen at runtime (see startForegroundCompat) so we
    // claim MICROPHONE only when RECORD_AUDIO is actually held (required on API 34+).
    private static final int FGS_TYPE_SPECIAL_USE = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
    private static final String PHONE_PACKAGE = "com.android.phone";
    private MinutesTracker minutesTracker;
    private double callStartMinutes = 0;

    // Action constants for notification buttons
    private static final String ACTION_PAUSE = "com.teletalker.app.services.CallDetector.pause";
    private static final String ACTION_RESUME = "com.teletalker.app.services.CallDetector.resume";
    private static final String ACTION_RESTORE = "com.teletalker.app.services.CallDetector.restore";
    private static final String ACTION_DELETE = "com.teletalker.app.services.CallDetector.delete";
    private static final String ACTION_TOGGLE_AI = "com.teletalker.app.services.CallDetector.toggle_ai";
    private static final String ACTION_CHANGE_AI_MODE = "com.teletalker.app.services.CallDetector.change_ai_mode";
    private static final String ACTION_TOGGLE_INJECTION = "com.teletalker.app.services.CallDetector.toggle_injection";
    private static final String EXTRA_TOKEN = "token";
    private static final String EXTRA_NOTIFICATION_ID = "notification_id";
    private static final String EXTRA_AI_MODE = "ai_mode";

    // SharedPreferences keys for AI configuration
//    private static final String PREFS_NAME = "teletalker_ai_config";
//    private static final String PREF_ELEVENLABS_API_KEY = "elevenlabs_api_key";
//    private static final String PREF_AGENT_ID = "agent_id";
//    private static final String PREF_AI_MODE = "ai_mode";
//    private static final String PREF_AI_ENABLED = "ai_enabled";
//    private static final String PREF_INJECTION_ENABLED = "injection_enabled";


    private TelecomManager telecomManager;

    // NEW: Service control flags
    private boolean isCallRecordingEnabled = true;
    private boolean isServiceEnabled = true;
    private boolean isAutoAnswerEnabled = false;
    private int autoAnswerDelay = 6; // seconds
    private boolean autoAnswerSpeaker = false;


    private Handler handler;
    private NotificationManager notificationManager;
    private PowerManager.WakeLock wakeLock;

    // Security token to prevent third-party interference
    private byte[] token;

    // Notification management - Enhanced for AI with Injection
    private int foregroundNotificationId;
    private Map<Integer, AICallRecorderWrapper> notificationIdsToRecorders = new HashMap<>();
    private Map<Integer, NotificationState> allNotificationIds = new HashMap<>();

    // Call tracking
    private Map<Call, AICallRecorderWrapper> callsToRecorders = new HashMap<>();

    // AI Configuration
    private PreferencesManager aiPreferences;
    private String elevenLabsApiKey;
    private String agentId;
    private AICallRecorderRefactored.AIMode currentAIMode = AICallRecorderRefactored.AIMode.SMART_ASSISTANT;
    private boolean isAIEnabled = true;
    private boolean isInjectionEnabled = true;
    static boolean isServiceRunning;

    public static boolean isServiceRunning() {
        return isServiceRunning;
    }

    // ===== STATIC CONFIGURATION METHODS =====


    private void broadcastCallStatus(String status, String phoneNumber, String contactName) {
        Log.d(TAG, "broadcastCallStatus: " + status + "  phoneNumber:"+ phoneNumber);
        StatusBroadcastManager.broadcastCallStatus(this, status, phoneNumber, contactName);
    }


    private void checkAndPrepareScheduledCall(Call call) {
        if (call.getDetails().getHandle() == null) return;

        String phoneNumber = call.getDetails().getHandle().getSchemeSpecificPart();

        // Check if there's a pending scheduled call for this number
        String pendingPhone = aiPreferences.getString("pending_scheduled_call_phone", null);

        if (pendingPhone != null && pendingPhone.equals(phoneNumber)) {
            Log.d(TAG, "🎯 SCHEDULED CALL DETECTED for: " + phoneNumber);

            String conversationNotes = aiPreferences.getString("pending_scheduled_call_notes", "");
            long callId = aiPreferences.getLong("pending_scheduled_call_id", -1);

            if (!conversationNotes.isEmpty()) {
                Log.d(TAG, "📝 Loading AI conversation notes: " + conversationNotes);

                // Store notes AND outbound flag
                aiPreferences.putString("current_call_ai_notes", conversationNotes);
                aiPreferences.putBoolean("current_call_is_outbound", true); // ← ADD THIS
            }
        }
    }

    private void configureAIForScheduledCall(String conversationNotes) {
        Log.d(TAG, "🤖 Configuring AI with scheduled conversation notes");

        // Store the notes temporarily so they can be used when AI connects
        // The AI will use these notes to guide the conversation
        aiPreferences.putString("current_call_ai_notes", conversationNotes);

        // You can also send these notes directly to ElevenLabs if needed
        // This would be done in the AICallRecorderRefactored when it connects
    }


    // ===== ENHANCED WRAPPER AND STATE CLASSES =====

    private static class NotificationState {
        final int titleResId;
        final String message;
        final boolean canShowDelete;
        final boolean isPaused;
        final boolean isHolding;
        final boolean isAIConnected;
        final boolean isAIResponding;
        final AICallRecorderRefactored.AIMode aiMode;
        final boolean isAudioInjectionActive;
        final String audioInjectionMethod;

        NotificationState(int titleResId, String message, boolean canShowDelete, boolean isPaused,
                          boolean isHolding, boolean isAIConnected, boolean isAIResponding,
                          AICallRecorderRefactored.AIMode aiMode, boolean isAudioInjectionActive,
                          String audioInjectionMethod) {
            this.titleResId = titleResId;
            this.message = message;
            this.canShowDelete = canShowDelete;
            this.isPaused = isPaused;
            this.isHolding = isHolding;
            this.isAIConnected = isAIConnected;
            this.isAIResponding = isAIResponding;
            this.aiMode = aiMode;
            this.isAudioInjectionActive = isAudioInjectionActive;
            this.audioInjectionMethod = audioInjectionMethod;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (obj == null || getClass() != obj.getClass()) return false;
            NotificationState that = (NotificationState) obj;
            return titleResId == that.titleResId &&
                    canShowDelete == that.canShowDelete &&
                    isPaused == that.isPaused &&
                    isHolding == that.isHolding &&
                    isAIConnected == that.isAIConnected &&
                    isAIResponding == that.isAIResponding &&
                    isAudioInjectionActive == that.isAudioInjectionActive &&
                    aiMode == that.aiMode &&
                    (message != null ? message.equals(that.message) : that.message == null) &&
                    (audioInjectionMethod != null ? audioInjectionMethod.equals(that.audioInjectionMethod) : that.audioInjectionMethod == null);
        }
    }

    private static class AICallRecorderWrapper {
        enum State {
            NOT_STARTED, RECORDING, FINALIZING, COMPLETED
        }

        enum KeepState {
            KEEP, DISCARD, DISCARD_TOO_SHORT
        }

        final AICallRecorderRefactored recorder;
        final CallInfo callInfo;
        State state = State.NOT_STARTED;
        KeepState keepState = KeepState.KEEP;
        boolean isPaused = false;
        boolean isHolding = false;
        boolean isAIConnected = false;
        boolean isAIResponding = false;
        String lastAIResponse = "";
        Call call;

        // Audio Injection Status
        boolean isAudioInjectionActive = false;
        String audioInjectionMethod = "None";
        int injectedChunks = 0;
        long injectedBytes = 0;

        AICallRecorderWrapper(AICallRecorderRefactored recorder, CallInfo callInfo, Call call) {
            this.recorder = recorder;
            this.callInfo = callInfo;
            this.call = call;
        }

        String getOutputPath() {
            return callInfo.recordingFile != null ? callInfo.recordingFile : "Unknown";
        }

        String getAIStatusSummary() {
            StringBuilder status = new StringBuilder();

            if (callInfo.aiEnabled) {
                if (isAIConnected) {
                    status.append("🤖 AI Active");
                    if (isAudioInjectionActive) {
                        status.append(" + 🎧 Injecting (").append(audioInjectionMethod).append(")");
                    }
                    if (isAIResponding) {
                        status.append(" 🗣️ Speaking");
                    }
                } else {
                    status.append("🤖 AI Connecting...");
                }
            } else {
                status.append("🤖 AI Disabled");
            }

            return status.toString();
        }
    }

    private static class CallInfo {
        String phoneNumber;
        String contactName;
        String direction; // "in", "out", "conference"
        long callStartTime;
        long callAnswerTime;
        boolean isRecorded;
        public CallRecorder.RecordingMode recordingMode;  // ✅ CHANGE FROM AICallRecorder.RecordingMode

        String recordingFile;
        AICallRecorderRefactored.AIMode aiMode;
        boolean aiEnabled;
        boolean injectionEnabled;

        CallInfo() {
            isRecorded = false;
            callStartTime = System.currentTimeMillis();
            aiEnabled = true;
            injectionEnabled = true;
        }
    }




    @Override
    public void onCreate() {
        super.onCreate();
        Log.d(TAG, "🚀 TeleTalker AI InCall Service with Injection created");

        handler = new Handler(Looper.getMainLooper());
        notificationManager = getSystemService(NotificationManager.class);
        telecomManager = getSystemService(TelecomManager.class); // ADD THIS LINE

        // Initialize AI configuration
        initializeAIConfiguration();

        // Generate security token
        token = new byte[128];
        new Random().nextBytes(token);

        // Generate foreground notification ID
        foregroundNotificationId = generateNotificationId();

        createNotificationChannel();

        acquireWakeLock();

        // Log comprehensive configuration status
        logAIConfigurationStatus();
        loadServiceControlFlags();
        //TODO:this
        try {
            minutesTracker = new MinutesTracker(this);
            minutesTracker.setListener(new MinutesTracker.OnMinutesUpdateListener() {
                @Override
                public void onMinutesUpdated(double remaining) {
                    Log.d(TAG, "Minutes remaining: " + remaining);
                    // Broadcast to update UI
                    Intent intent = new Intent("com.teletalker.MINUTES_UPDATE");
                    intent.putExtra("remaining", remaining);
                    sendBroadcast(intent);
                }

                @Override
                public void onMinutesExhausted() {
                    Log.w(TAG, "Minutes exhausted - stopping call");
                    ScheduledCallHelper.getAllScheduledCallsAsync(getApplicationContext(), calls -> {
                        for (ScheduledCallHelper.CallInfo call : calls) {
                            ScheduledCallHelper.markCallCancelledAsync(getApplicationContext(), call.callId, "Insufficient minutes");
                        }
                        Toast.makeText(getApplicationContext(), calls + " scheduled calls cancelled: No minutes",
                                Toast.LENGTH_LONG).show();
                    });
                    // Stop all active calls
                    for (Call call : callsToRecorders.keySet()) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            call.disconnect();
                        }
                    }
                }
            });
        } catch (Exception e) {
            Log.d(TAG, "onCreate: " + e.toString());

        }
    }


    private void startForegroundWithStandbyNotification() {
        try {
            Notification notification = createStandbyNotification();
            startForegroundCompat(foregroundNotificationId, notification);
            Log.d(TAG, "✅ Started as foreground service with standby notification");
        } catch (Exception e) {
            Log.e(TAG, "❌ CRITICAL: Failed to start foreground!", e);
            // Try with minimal notification as last resort
            try {
                Notification minimalNotification = new NotificationCompat.Builder(this, CHANNEL_ID)
                        .setContentTitle("TeleTalker")
                        .setContentText("Service starting...")
                        .setSmallIcon(android.R.drawable.ic_menu_call)
                        .setPriority(NotificationCompat.PRIORITY_LOW)
                        .build();
                startForegroundCompat(foregroundNotificationId, minimalNotification);
                Log.d(TAG, "✅ Started with minimal notification");
            } catch (Exception e2) {
                Log.e(TAG, "❌ FATAL: Cannot start foreground!", e2);
            }
        }
    }

    private Notification createStandbyNotification() {
        Intent homeIntent = new Intent(this, HomeActivity.class);
        PendingIntent pendingIntent = PendingIntent.getActivity(
                this, 0, homeIntent,
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ?
                        PendingIntent.FLAG_IMMUTABLE : PendingIntent.FLAG_UPDATE_CURRENT
        );

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("TeleTalker AI Assistant")
                .setContentText("Ready - Waiting for calls...")
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .build();
    }



    private void loadServiceControlFlags() {
        // Load service control configuration
        isServiceEnabled = aiPreferences.getBoolean(PreferencesManager.IS_BOT_ACTIVE, true);
        isCallRecordingEnabled = aiPreferences.getBoolean(PreferencesManager.PREF_CALL_RECORDING_ENABLED, true);
        isAutoAnswerEnabled = aiPreferences.getBoolean(PreferencesManager.PREF_AUTO_ANSWER_ENABLED, true);
        autoAnswerDelay = aiPreferences.getInt(PreferencesManager.PREF_AUTO_ANSWER_DELAY, 0);

        Log.d(TAG, "Service Control Loaded - Service: " + isServiceEnabled +
                ", Recording: " + isCallRecordingEnabled + ", Auto Answer: " + isAutoAnswerEnabled);
    }


    private void initializeAIConfiguration() {
        aiPreferences = PreferencesManager.getInstance(this);

        elevenLabsApiKey = aiPreferences.getApiKey();
        agentId = aiPreferences.getSelectedAgentId();
        isAIEnabled = aiPreferences.isBotActive();
        isInjectionEnabled = aiPreferences.getBoolean(PreferencesManager.PREF_INJECTION_ENABLED, true);
        String aiModeString = aiPreferences.getString(PreferencesManager.PREF_AI_MODE, AICallRecorderRefactored.AIMode.SMART_ASSISTANT.name());
        try {
            currentAIMode = AICallRecorderRefactored.AIMode.valueOf(aiModeString);
        } catch (IllegalArgumentException e) {
            currentAIMode = AICallRecorderRefactored.AIMode.SMART_ASSISTANT;
        }
    }

    private void logAIConfigurationStatus() {
        Log.d(TAG, "═══════════════════════════════════════════════");
        Log.d(TAG, "🤖 AI CONFIGURATION STATUS:");
        Log.d(TAG, "✅ AI Enabled: " + isAIEnabled);
        Log.d(TAG, "🔑 API Key: " + (elevenLabsApiKey != null ? "***SET*** " + elevenLabsApiKey : "NOT SET"));
        Log.d(TAG, "🆔 Agent ID: " + (agentId != null ? agentId : "NOT SET"));
        Log.d(TAG, "🎯 AI Mode: " + currentAIMode);
        Log.d(TAG, "🎧 Audio Injection: " + (isInjectionEnabled ? "ENABLED" : "DISABLED"));
        Log.d(TAG, "🎉 Ready for AI calls: " + (isAIEnabled && elevenLabsApiKey != null && agentId != null));
        Log.d(TAG, "═══════════════════════════════════════════════");
    }


    // ===== ENHANCED NOTIFICATION ACTION HANDLING =====

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // Handle notification action intents ONLY
        try {

//            if (notificationIdsToRecorders.isEmpty()) {
//                try {
//                    Notification notification = createStandbyNotification();
//                    startForeground(foregroundNotificationId, notification);
//                } catch (Exception e) {
//                    Log.e(TAG, "Error starting foreground in onStartCommand", e);
//                }
//            }


            byte[] receivedToken = intent != null ? intent.getByteArrayExtra(EXTRA_TOKEN) : null;
            if (receivedToken != null && java.util.Arrays.equals(receivedToken, token)) {
                int notificationId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, -1);
                if (notificationId != -1) {
                    handleNotificationAction(intent.getAction(), intent, notificationId);
                }
            } else if (receivedToken != null) {
                Log.w(TAG, "Invalid token received in intent");
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to handle intent: " + intent, e);
        }
        isServiceRunning = true;
        stopSelf(startId);
        return START_NOT_STICKY;
    }

    private void handleNotificationAction(String action, Intent intent, int notificationId) {
        AICallRecorderWrapper wrapper = notificationIdsToRecorders.get(notificationId);
        if (wrapper == null) return;

        switch (action) {
            case ACTION_PAUSE:
                wrapper.isPaused = true;
                pauseRecording(wrapper);
                break;
            case ACTION_RESUME:
                wrapper.isPaused = false;
                resumeRecording(wrapper);
                break;
            case ACTION_RESTORE:
                wrapper.keepState = AICallRecorderWrapper.KeepState.KEEP;
                break;
            case ACTION_DELETE:
                wrapper.keepState = AICallRecorderWrapper.KeepState.DISCARD;
                break;
            case ACTION_TOGGLE_AI:
                toggleAI(wrapper);
                break;
            case ACTION_CHANGE_AI_MODE:
                changeAIMode(wrapper, intent);
                break;
            case ACTION_TOGGLE_INJECTION:
                toggleAudioInjection(wrapper);
                break;
        }
        updateForegroundState();
    }

    private void toggleAI(AICallRecorderWrapper wrapper) {
        wrapper.callInfo.aiEnabled = !wrapper.callInfo.aiEnabled;

        if (wrapper.callInfo.aiEnabled && elevenLabsApiKey != null && agentId != null) {
            wrapper.recorder.setElevenLabsConfig(elevenLabsApiKey, agentId);
            wrapper.recorder.setAIMode(currentAIMode);
        }

        Log.d(TAG, "🤖 AI toggled for call: " + wrapper.callInfo.aiEnabled);
    }

    private void changeAIMode(AICallRecorderWrapper wrapper, Intent intent) {
        String aiModeString = intent.getStringExtra(EXTRA_AI_MODE);
        if (aiModeString != null) {
            try {
                AICallRecorderRefactored.AIMode newMode = AICallRecorderRefactored.AIMode.valueOf(aiModeString);
                wrapper.recorder.setAIMode(newMode);
                wrapper.callInfo.aiMode = newMode;
                Log.d(TAG, "🎯 AI mode changed to: " + newMode);
            } catch (IllegalArgumentException e) {
                Log.e(TAG, "Invalid AI mode: " + aiModeString);
            }
        }
    }

    private void toggleAudioInjection(AICallRecorderWrapper wrapper) {
        wrapper.callInfo.injectionEnabled = !wrapper.callInfo.injectionEnabled;
        Log.d(TAG, "🎧 Audio injection toggled for call: " + wrapper.callInfo.injectionEnabled);
    }

    private void pauseRecording(AICallRecorderWrapper wrapper) {
        Log.d(TAG, "🔸 Pausing AI recording");
        updateForegroundState();
    }

    private void resumeRecording(AICallRecorderWrapper wrapper) {
        Log.d(TAG, "▶️ Resuming AI recording");
        updateForegroundState();
    }

    // ===== CALL STATE MANAGEMENT =====

    private final Call.Callback callCallback = new Call.Callback() {
        @RequiresPermission(Manifest.permission.RECORD_AUDIO)
        @Override
        public void onStateChanged(Call call, int state) {
            super.onStateChanged(call, state);
            Log.d(TAG, "📞 Call state changed: " + call + ", " + state);
            handleStateChange(call, state);
        }

        @Override
        public void onDetailsChanged(Call call, Call.Details details) {
            super.onDetailsChanged(call, details);
            Log.d(TAG, "📞 Call details changed: " + call + ", " + details);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                handleDetailsChange(call, details);
            }
            handleStateChange(call, null);
        }

        @Override
        public void onCallDestroyed(Call call) {
            super.onCallDestroyed(call);
            Log.d(TAG, "📞 Call destroyed: " + call);
            requestStopRecording(call);
        }
    };

    @Override
    public void onCallAdded(Call call) {
        super.onCallAdded(call);

        Log.d(TAG, "📞 InCallService - Call Added");

        if (!isServiceEnabled) {
            Log.d(TAG, "⚠️ Service is disabled, ignoring call");
            return;
        }


        Log.d(TAG, "📞 NEW CALL ADDED: " + getCallInfo(call));

        call.registerCallback(callCallback);

        if (isIncomingCall(call) && isAutoAnswerEnabled) {
            handleAutoAnswer(call);
        }

        handleStateChange(call, null);
    }

    @Override
    public void onCallRemoved(Call call) {
        super.onCallRemoved(call);
        Log.d(TAG, "📞 CALL REMOVED: " + getCallInfo(call));

        requestStopRecording(call);
    }

    private void handleStateChange(Call call, Integer state) {
        int callState = state != null ? state :
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ?
                        call.getDetails().getState() : call.getState());

        Log.d(TAG, "📞 Handle state change: " + getCallStateString(callState));
        //TODO:this

        if (callState == Call.STATE_RINGING || callState == Call.STATE_ACTIVE) {
            checkAndPrepareScheduledCall(call);
        }


        if (call.getParent() != null) {
            Log.v(TAG, "⚠️ Ignoring state change of conference call child");
            return;
        }

//        if (callState == Call.STATE_ACTIVE) {
//            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
//                Log.w(TAG, "❌ Cannot start recording due to missing permission");
//                return;
//            }
//            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
//                startAIRecording(call);
//            }
//        } else if (callState == Call.STATE_DISCONNECTING || callState == Call.STATE_DISCONNECTED) {
//            statusToBoard = "ENDING";
//            broadcastCallStatus(statusToBoard, phoneNumber, contactName);
//
//            requestStopRecording(call);
//        }


        // Extract call info
        String phoneNumber = "";
        String contactName = "Unknown";

        if (call.getDetails().getHandle() != null) {
            phoneNumber = call.getDetails().getHandle().getSchemeSpecificPart();
            contactName = getContactName(phoneNumber);
        }

        // Broadcast call status based on state
        String statusToBoard = "IDLE";

        if (callState == Call.STATE_RINGING) {
            statusToBoard = "RINGING";
            broadcastCallStatus(statusToBoard, phoneNumber, contactName);
        } else if (callState == Call.STATE_ACTIVE) {
            statusToBoard = "ACTIVE";
            broadcastCallStatus(statusToBoard, phoneNumber, contactName);
            // Start AI recording
            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startAIRecording(call);
                }
            }else{
                Log.d(TAG, "handleStateChange: " + "ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)\n" +
                        "                    == PackageManager.PERMISSION_GRANTED");
            }
        } else if (callState == Call.STATE_HOLDING) {
            statusToBoard = "HOLDING";
            broadcastCallStatus(statusToBoard, phoneNumber, contactName);
        } else if (callState == Call.STATE_DISCONNECTING || callState == Call.STATE_DISCONNECTED) {
            statusToBoard = "ENDING";
            broadcastCallStatus(statusToBoard, phoneNumber, contactName);
            // After a delay, broadcast IDLE
            handler.postDelayed(() -> {
                broadcastCallStatus("IDLE", "", "");
            }, 1000);
            requestStopRecording(call);
        }


        // Update holding state
        AICallRecorderWrapper wrapper = callsToRecorders.get(call);
        if (wrapper != null) {
            wrapper.isHolding = (callState == Call.STATE_HOLDING);
            updateForegroundState();
        }
    }

    @RequiresApi(api = Build.VERSION_CODES.Q)
    private void handleDetailsChange(Call call, Call.Details details) {
        Call parentCall = call.getParent();
        AICallRecorderWrapper wrapper = parentCall != null ?
                callsToRecorders.get(parentCall) : callsToRecorders.get(call);

        if (wrapper != null) {
            extractCallDetails(call, wrapper.callInfo);
            updateForegroundState();
        }
    }

    // ===== ENHANCED AI RECORDING WITH INJECTION =====


    private boolean isIncomingCall(Call call) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return call.getDetails().getCallDirection() == Call.Details.DIRECTION_INCOMING;
        }
        // For older versions, check if call state is ringing
        return call.getState() == Call.STATE_RINGING;
    }


    private void debugPermissions() {
        try {
            PackageManager pm = getPackageManager();
            int result = pm.checkPermission("android.permission.ANSWER_PHONE_CALLS", getPackageName());
            Log.d(TAG, "ANSWER_PHONE_CALLS permission status: " +
                    (result == PackageManager.PERMISSION_GRANTED ? "GRANTED" : "DENIED"));

            // Also check what permissions we actually have
            PackageInfo info = pm.getPackageInfo(getPackageName(), PackageManager.GET_PERMISSIONS);
            Log.d(TAG, "Requested permissions: " + Arrays.toString(info.requestedPermissions));
        } catch (Exception e) {
            Log.e(TAG, "Error checking permissions: " + e.getMessage());
        }
    }


    private void handleAutoAnswer(Call call) {
        if (!aiPreferences.isAutoAnswerEnabled())
            return;
        Log.d(TAG, "📞 AUTO ANSWER: scheduling answer in " + autoAnswerDelay + "s");

        handler.postDelayed(() -> {
            if (call == null || call.getState() != Call.STATE_RINGING) {
                return;
            }

            // PRIMARY (Android 14 / One UI 6 and all modern devices): answer
            // in-code through the InCallService Call API. This is the official,
            // OEM-agnostic path. Required on Android 14, where Samsung ignores
            // the old keyevent-injection script on the incoming-call screen.
            boolean answeredInCode = answerCallInCode(call);

            // FALLBACK (keeps the proven Android 12 path): if the call is still
            // ringing shortly after, simulate the answer via the shell script
            // (KEYCODE_HEADSETHOOK + swipe) as before.
            handler.postDelayed(() -> {
                if (call.getState() == Call.STATE_RINGING) {
                    Log.w(TAG, "⚠️ AUTO ANSWER: still ringing after in-code answer="
                            + answeredInCode + "; falling back to script");
                    boolean success = executeAnswerScript();
                    Log.d(TAG, success ? "✅ AUTO ANSWER: script executed"
                            : "❌ AUTO ANSWER: script failed");
                } else {
                    Log.d(TAG, "✅ AUTO ANSWER: answered in-code");
                }
            }, 1200);
        }, autoAnswerDelay * 1000);
    }

    /**
     * Answer the ringing call directly via the InCallService Call API.
     * Works on Android 6+ and is the reliable path on Android 14 / One UI 6,
     * where simulated key events no longer dismiss the incoming-call UI.
     */
    private boolean answerCallInCode(Call call) {
        try {
            if (!hasAutoAnswerPermission()) {
                Log.w(TAG, "AUTO ANSWER: ANSWER_PHONE_CALLS not granted; skipping in-code answer");
                return false;
            }
            call.answer(VideoProfile.STATE_AUDIO_ONLY);
            Log.d(TAG, "📞 AUTO ANSWER: call.answer(AUDIO_ONLY) invoked");
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "AUTO ANSWER: in-code answer failed: " + t.getMessage());
            return false;
        }
    }

    private boolean executeAnswerScript() {
        try {
            String scriptPath = "/data/local/tmp/call_injector/answer_call.sh";
            String[] command = {
                    "su", "-c",
                    "sh " + scriptPath + " answer"
            };

            Log.d(TAG, "Executing: " + String.join(" ", command));

            Process process = Runtime.getRuntime().exec(command);

            // Monitor output in separate thread (CRITICAL!)
            StringBuilder output = new StringBuilder();
            Thread outputReader = new Thread(() -> {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()));
                     BufferedReader errorReader = new BufferedReader(new InputStreamReader(process.getErrorStream()))) {

                    String line;
                    while ((line = reader.readLine()) != null) {
                        output.append("OUT: ").append(line).append("\n");
                        Log.d(TAG, "Script output: " + line);
                    }

                    while ((line = errorReader.readLine()) != null) {
                        output.append("ERR: ").append(line).append("\n");
                        Log.w(TAG, "Script error: " + line);
                    }

                } catch (IOException e) {
                    Log.e(TAG, "Error reading script output", e);
                }
            }, "AnswerScriptReader");

            outputReader.start();

            // Wait with timeout (CRITICAL!)
            boolean finished = process.waitFor(30, TimeUnit.SECONDS);

            if (!finished) {
                Log.w(TAG, "Script timeout, force killing");
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
                return false;
            }

            // Wait for output reader to finish
            outputReader.join(3000);

            int exitCode = process.exitValue();
            Log.d(TAG, "Script exit code: " + exitCode);

            return exitCode == 0;

        } catch (Exception e) {
            Log.e(TAG, "Script execution error", e);
            return false;
        }
    }

    private void enableSpeakerphone(boolean enable) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                android.media.AudioManager audioManager = getSystemService(android.media.AudioManager.class);
                if (audioManager != null) {
                    audioManager.setSpeakerphoneOn(enable);
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "❌ Error toggling speakerphone: " + e.getMessage());
        }
    }

    private boolean hasAutoAnswerPermission() {
        return ActivityCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS)
                == PackageManager.PERMISSION_GRANTED;
    }


    public boolean isServiceEnabled() { return isServiceEnabled; }
    public boolean isRecordingEnabled() { return isCallRecordingEnabled; }
    public boolean isAutoAnswerConfigured() { return isAutoAnswerEnabled; }


    @RequiresApi(api = Build.VERSION_CODES.Q)
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private void startAIRecording(Call call) {

        Log.d(TAG, "🔇 Recording disabled by configuration (Service: " + isServiceEnabled +
                ", Recording: " + isCallRecordingEnabled + ")");

        if (!isServiceEnabled || !isCallRecordingEnabled) {
            Log.d(TAG, "🔇 Recording disabled by configuration (Service: " + isServiceEnabled +
                    ", Recording: " + isCallRecordingEnabled + ")");
            return;
        }

        if (!hasRecordAudioPermission()) {
            Log.w(TAG, "❌ Required permissions have not been granted");
            return;
        }

        if (callsToRecorders.containsKey(call)) {
            Log.d(TAG, "⚠️ Already recording this call");
            return;
        }

        String callPackage = call.getDetails().getAccountHandle().getComponentName().getPackageName();
        if (!callPackage.equals(PHONE_PACKAGE)) {
            Log.w(TAG, "⚠️ Ignoring call associated with package: " + callPackage);
            return;
        }

        try {
            Log.d(TAG, "╔═══════════════════════════════════════════════════════");
            Log.d(TAG, "🎙️ STARTING AI-ENHANCED RECORDING WITH INJECTION");
            Log.d(TAG, "╚═══════════════════════════════════════════════════════");

            CallInfo callInfo = new CallInfo();
            extractCallDetails(call, callInfo);
            // startAIRecording runs only once a call is ACTIVE (answered/connected), so
            // stamp the answer time here. Without this callAnswerTime stays 0, the saved
            // duration is always "", and getMissedCount() would count every call as missed.
            callInfo.callAnswerTime = System.currentTimeMillis();
            // Per-call AI choice (from "Call Now") overrides the global bot toggle for
            // this one OUTGOING call only; falls back to the global state otherwise.
            // Gating on direction ensures an incoming call can never consume/steal the
            // override the user set for a call they placed.
            Boolean aiOverride = null;
            if (!isIncomingCall(call)) {
                aiOverride = aiPreferences.consumePendingOutgoingAiCall();
            }
            callInfo.aiEnabled = (aiOverride != null) ? aiOverride : isAIEnabled;
            callInfo.aiMode = currentAIMode;
            callInfo.injectionEnabled = isInjectionEnabled;

            //TODO:this
//            // Log scheduled call detection
            if (callInfo.phoneNumber != null) {
                        ScheduledCallHelper.findActiveCallByPhoneNumber(this, callInfo.phoneNumber, new ScheduledCallHelper.CallInfoCallback() {
                            @Override
                            public void onCallInfoFound(ScheduledCallHelper.CallInfo scheduledCall) {
                                if (scheduledCall != null) {
                                    Log.d(TAG, "🎯 SCHEDULED CALL DETECTED!");
                                    Log.d(TAG, "   Purpose: " + scheduledCall.purpose);
                                    Log.d(TAG, "   Notes: " + (scheduledCall.notes != null ?
                                            scheduledCall.notes.substring(0, Math.min(50, scheduledCall.notes.length())) + "..." : "none"));
                                }
                            }

                            @Override
                            public void onCallInfoNotFound() {
                            }

                            @Override
                            public void onError(Exception e) {
                            }
                        });

            }

            // Create AI-enhanced recorder
            AICallRecorderRefactored recorder = new AICallRecorderRefactored(this);
            AICallRecorderWrapper wrapper = new AICallRecorderWrapper(recorder, callInfo, call);

            callsToRecorders.put(call, wrapper);

            //TODO:this

            FirebaseFunctionsManager.getInstance().getBalance(new FirebaseFunctionsManager.OnBalanceCallback() {
                @Override
                public void onSuccess(UserBalance balance) {
                    callStartMinutes = balance.getFreeMinutesBalance() + balance.getPaidMinutesBalance();

                    if (callStartMinutes <= 0) {
                        Log.w(TAG, "No minutes available");
                        stopAIRecording(wrapper);
                        return;
                    }

                    minutesTracker.startTracking(callStartMinutes);
                }

                @Override
                public void onError(String error) {
                    Log.e(TAG, "Failed to get balance: " + error);
                }
            });


            // Generate notification ID
            int notificationId = notificationIdsToRecorders.isEmpty() ?
                    foregroundNotificationId : generateNotificationId();
            notificationIdsToRecorders.put(notificationId, wrapper);

            // Configure AI features if enabled and credentials available
            if (callInfo.aiEnabled && elevenLabsApiKey != null && agentId != null) {
                Log.d(TAG, "🤖 CONFIGURING AI FEATURES WITH INJECTION");
                recorder.setElevenLabsConfig(elevenLabsApiKey, agentId);
                recorder.setAIMode(currentAIMode);

                Log.d(TAG, "✅ AI configured: Mode=" + currentAIMode + ", Agent=" + agentId +
                        ", Injection=" + (callInfo.injectionEnabled ? "ON" : "OFF"));
            } else {
                Log.d(TAG, "⚠️ AI NOT CONFIGURED - Recording without AI features");
                Log.d(TAG, "   - AI Enabled: " + callInfo.aiEnabled);
                Log.d(TAG, "   - API Key: " + (elevenLabsApiKey != null ? "SET" : "NOT SET"));
                Log.d(TAG, "   - Agent ID: " + (agentId != null ? "SET" : "NOT SET"));
            }

            // Setup comprehensive recording callback
            recorder.setCallback(new ComprehensiveAIRecordingCallback(wrapper));

            // Update foreground state
            updateForegroundState();

            // Start AI-enhanced recording with phone number
            String filename = generateRecordingFilename(callInfo);
            wrapper.state = AICallRecorderWrapper.State.RECORDING;

            Log.d(TAG, "🚀 STARTING RECORDING: " + filename + " for " + callInfo.phoneNumber);

            // ⭐ KEY CHANGE: Pass phone number to enable scheduled call detection
            boolean started = recorder.startRecording(filename, callInfo.phoneNumber);

            if (started) {
                Log.d(TAG, "✅ AI-ENHANCED RECORDING WITH INJECTION STARTED SUCCESSFULLY! 🎉");
                callInfo.isRecorded = true;
                callInfo.recordingFile = filename;

                // Log comprehensive AI status after initialization
                handler.postDelayed(() -> {
                    if (recorder.isRecording()) {
                        Log.d(TAG, "📊 COMPREHENSIVE AI STATUS CHECK:");
                        recorder.logEnhancedAIStatus();
                    }
                }, 5000);

            } else {
                Log.e(TAG, "❌ FAILED TO START AI-ENHANCED RECORDING");
                wrapper.state = AICallRecorderWrapper.State.COMPLETED;
            }

        } catch (Exception e) {
            Log.e(TAG, "💥 EXCEPTION STARTING AI RECORDING: " + e.getMessage(), e);
        }
    }

    private void requestStopRecording(Call call) {
        call.unregisterCallback(callCallback);

        AICallRecorderWrapper wrapper = callsToRecorders.get(call);
        if (wrapper != null) {
            stopAIRecording(wrapper);
            callsToRecorders.remove(call);
        }
    }

    private void stopAIRecording(AICallRecorderWrapper wrapper) {
        try {
            Log.d(TAG, "🛑 STOPPING AI RECORDING WITH INJECTION...");
            wrapper.state = AICallRecorderWrapper.State.FINALIZING;
            updateForegroundState();

            wrapper.recorder.stopRecording();
            wrapper.recorder.cleanup();
            Log.d(TAG, "✅ AI RECORDING WITH INJECTION STOPPED SUCCESSFULLY");

            wrapper.state = AICallRecorderWrapper.State.COMPLETED;

            // Save to database with injection info
            saveCallToDatabase(wrapper.callInfo);

            //TODO:this

//            // Clean up old SharedPreferences approach (can be removed eventually)
            aiPreferences.remove("current_call_ai_notes");
            aiPreferences.remove("pending_scheduled_call_notes");
            aiPreferences.remove("pending_scheduled_call_phone");
            aiPreferences.remove("pending_scheduled_call_id");

            minutesTracker.stopTracking();
            minutesTracker.updateFirebase(wrapper.callInfo.phoneNumber, wrapper.callInfo.recordingFile);


            // Schedule removal from notifications
            handler.postDelayed(() -> {
                onRecorderExited(wrapper);
            }, 3000);

        } catch (Exception e) {
            Log.e(TAG, "❌ Error stopping AI recording: " + e.getMessage());
            wrapper.state = AICallRecorderWrapper.State.COMPLETED;
            onRecorderExited(wrapper);
        }
    }

    public String getCurrentCallAINotes() {
        return aiPreferences.getString("current_call_ai_notes", "");
    }

    /**
     * Check if current call is a scheduled call
     */
    public boolean isScheduledCall() {
        String notes = aiPreferences.getString("current_call_ai_notes", "");
        return !notes.isEmpty();
    }


    private void onRecorderExited(AICallRecorderWrapper wrapper) {
        notificationIdsToRecorders.values().removeIf(w -> w == wrapper);
        updateForegroundState();
    }

    // ===== COMPREHENSIVE AI RECORDING CALLBACK =====

    private class ComprehensiveAIRecordingCallback implements AICallRecorderRefactored.AIRecordingCallback {
        private final AICallRecorderWrapper wrapper;

        ComprehensiveAIRecordingCallback(AICallRecorderWrapper wrapper) {
            this.wrapper = wrapper;
        }

        @Override
        public void onRecordingStarted(CallRecorder.RecordingMode mode) {
            wrapper.callInfo.recordingMode = mode;
            Log.d(TAG, "✅ RECORDING STARTED: " + mode.getDescription());
            updateForegroundState();
        }

        @Override
        public void onRecordingFailed(String reason) {
            Log.e(TAG, "❌ RECORDING FAILED: " + reason);

            StatusBroadcastManager.broadcastAIStatus(CallDetector.this, "ERROR", false, false, "Recording failed: " + reason);


            wrapper.callInfo.isRecorded = false;
            wrapper.state = AICallRecorderWrapper.State.COMPLETED;
            updateForegroundState();
        }

        @Override
        public void onRecordingStopped(String filename, long duration) {
            if (wrapper.callInfo != null && filename != null) {
                wrapper.callInfo.recordingFile = new File(filename).getName();
                wrapper.callInfo.isRecorded = true;
            }
            Log.d(TAG, "🛑 RECORDING STOPPED: " + filename + " (" + (duration / 1000) + "s)");
            updateForegroundState();
        }

        @Override
        public void onAIConnected() {
            wrapper.isAIConnected = true;
            Log.d(TAG, "🤖 AI CONNECTED FOR CALL! 🎉");
            updateForegroundState();
        }

        @Override
        public void onAIDisconnected() {
            wrapper.isAIConnected = false;
            wrapper.isAIResponding = false;
            wrapper.isAudioInjectionActive = false;
            Log.d(TAG, "🔌 AI DISCONNECTED FROM CALL");
            updateForegroundState();
        }

        @Override
        public void onAIError(String error) {
            wrapper.isAIConnected = false;
            wrapper.isAIResponding = false;
            wrapper.isAudioInjectionActive = false;
            Log.e(TAG, "⚠️ AI ERROR: " + error);
            updateForegroundState();
        }

        @Override
        public void onAIResponse(String transcript, boolean isPlaying) {
            wrapper.isAIResponding = isPlaying;
            wrapper.lastAIResponse = transcript;
            Log.d(TAG, "🗣️ AI RESPONSE: '" + transcript + "'" + (isPlaying ? " (PLAYING)" : ""));
            updateForegroundState();
        }

        @Override
        public void onEndCallRequested() {
            // The ElevenLabs agent invoked end_call — the AI is done. Hang up the
            // phone call automatically (previously it stayed open until the remote
            // party disconnected). Small delay lets the AI's closing line finish.
            final Call call = wrapper != null ? wrapper.call : null;
            if (call == null) {
                Log.w(TAG, "🔚 onEndCallRequested but no Call to disconnect");
                return;
            }
            Log.d(TAG, "🔚 AI finished — auto-ending call in 3s");
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        Log.d(TAG, "🔚 Disconnecting call — AI conversation complete");
                        call.disconnect();
                    }
                } catch (Exception e) {
                    Log.e(TAG, "Failed to auto-end call: " + e.getMessage());
                }
            }, 3000);
        }

        @Override
        public void onAIStreamingStarted(String audioSource) {

        }

        @Override
        public void onAIStreamingStopped() {

        }

        // Audio Injection Callbacks
        @Override
        public void onAudioInjectionStarted(String method) {
            wrapper.isAudioInjectionActive = true;
            wrapper.audioInjectionMethod = method;
            Log.d(TAG, "🎧 AUDIO INJECTION STARTED: " + method + " 🎯");
            updateForegroundState();
        }

        @Override
        public void onAudioInjectionStopped() {
            wrapper.isAudioInjectionActive = false;
            wrapper.audioInjectionMethod = "None";
            Log.d(TAG, "🎧 AUDIO INJECTION STOPPED");
            updateForegroundState();
        }

        @Override
        public void onAudioInjected(int chunkSize, long totalBytes) {
            wrapper.injectedChunks++;
            wrapper.injectedBytes = totalBytes;
            Log.v(TAG, "🎯 AUDIO INJECTED: " + chunkSize + " bytes (Total: " + totalBytes + " bytes, Chunks: " + wrapper.injectedChunks + ")");
            // Update notification periodically
            if (wrapper.injectedChunks % 50 == 0) {
                updateForegroundState();
            }
        }

        @Override
        public void onAudioInjectionError(String error) {
            Log.e(TAG, "💥 AUDIO INJECTION ERROR: " + error);
            wrapper.isAudioInjectionActive = false;
            updateForegroundState();
        }

        @Override
        public void onConnectionHealthChanged(boolean healthy) {
            Log.e(TAG, "💥 onConnectionHealthChanged healthy: " + healthy);

        }

        @Override
        public void onAudioQualityChanged(String quality, String reason) {
            Log.e(TAG, "💥 onAudioQualityChanged quality: " + quality + "  reason:" + reason);

        }

        @Override
        public void onSilenceDetected(long durationMs) {
            Log.e(TAG, "💥 onSilenceDetected durationMs=: " + durationMs);

        }

        @Override
        public void onSpeechDetected(long durationMs) {
            Log.e(TAG, "💥 onSpeechDetected: durationMs=" + durationMs);

        }
    }

    /**
     * Promotes this service to the foreground without ever crashing on Android 14+.
     * The goal is "always foreground, grab the mic whenever we're allowed to":
     *   - API 34+: claim MICROPHONE only when RECORD_AUDIO is actually granted
     *     (a mic-typed FGS throws SecurityException otherwise); else fall back to
     *     SPECIAL_USE so the service still runs and call handling isn't lost.
     *   - API 29–33: mic type is safe (permission enforcement starts at 34).
     *   - Any failure degrades to an untyped foreground start rather than crashing.
     */
    private void startForegroundCompat(int notificationId, Notification notification) {
        int type;
        if (Build.VERSION.SDK_INT >= 34) {
            boolean micGranted = checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED;
            type = micGranted
                    ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    : FGS_TYPE_SPECIAL_USE;
        } else if (Build.VERSION.SDK_INT >= 29) {
            type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
        } else {
            type = 0;
        }
        try {
            ServiceCompat.startForeground(this, notificationId, notification, type);
        } catch (Exception e) {
            Log.e(TAG, "startForeground(type=" + type + ") failed; retrying untyped: " + e.getMessage());
            try {
                ServiceCompat.startForeground(this, notificationId, notification, 0);
            } catch (Exception e2) {
                Log.e(TAG, "startForeground untyped also failed", e2);
            }
        }
    }

    // ===== ENHANCED NOTIFICATION SYSTEM =====

    @SuppressLint("ForegroundServiceType")
    private void updateForegroundState() {
        if (notificationIdsToRecorders.isEmpty()) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            return;
        }

        // Cancel and remove notifications for recorders that have exited
        for (int notificationId : allNotificationIds.keySet().toArray(new Integer[0])) {
            if (!notificationIdsToRecorders.containsKey(notificationId)) {
                if (notificationId != foregroundNotificationId) {
                    notificationManager.cancel(notificationId);
                }
                allNotificationIds.remove(notificationId);
            }
        }

        // Reassign the foreground notification if needed
        if (!notificationIdsToRecorders.containsKey(foregroundNotificationId)) {
            Map.Entry<Integer, AICallRecorderWrapper> entry = notificationIdsToRecorders.entrySet().iterator().next();
            int oldNotificationId = entry.getKey();
            AICallRecorderWrapper wrapper = entry.getValue();

            notificationIdsToRecorders.remove(oldNotificationId);
            notificationManager.cancel(oldNotificationId);
            allNotificationIds.remove(oldNotificationId);
            notificationIdsToRecorders.put(foregroundNotificationId, wrapper);
        }

        // Create/update notifications with AI and injection status
        for (Map.Entry<Integer, AICallRecorderWrapper> entry : notificationIdsToRecorders.entrySet()) {
            int notificationId = entry.getKey();
            AICallRecorderWrapper wrapper = entry.getValue();

            NotificationState newState = createNotificationState(wrapper);
            NotificationState currentState = allNotificationIds.get(notificationId);

            if (newState.equals(currentState)) {
                continue;
            }

            Notification notification = createNotificationForWrapper(wrapper, notificationId);

            if (notificationId == foregroundNotificationId) {
                startForegroundCompat(notificationId, notification);
            } else {
                notificationManager.notify(notificationId, notification);
            }

            allNotificationIds.put(notificationId, newState);
        }
    }

    private NotificationState createNotificationState(AICallRecorderWrapper wrapper) {
        int titleResId;
        boolean canShowDelete;

        switch (wrapper.state) {
            case NOT_STARTED:
                titleResId = R.string.app_name;
                canShowDelete = true;
                break;
            case RECORDING:
                if (wrapper.isHolding) {
                    titleResId = R.string.app_name;
                } else if (wrapper.isPaused) {
                    titleResId = R.string.app_name;
                } else {
                    titleResId = R.string.app_name;
                }
                canShowDelete = true;
                break;
            case FINALIZING:
            case COMPLETED:
            default:
                titleResId = R.string.app_name;
                canShowDelete = false;
                break;
        }

        String message = wrapper.getOutputPath();
        if (wrapper.keepState == AICallRecorderWrapper.KeepState.DISCARD) {
            message += "\n\nMarked for deletion";
        }

        return new NotificationState(titleResId, message, canShowDelete, wrapper.isPaused,
                wrapper.isHolding, wrapper.isAIConnected, wrapper.isAIResponding,
                wrapper.callInfo.aiMode, wrapper.isAudioInjectionActive,
                wrapper.audioInjectionMethod);
    }

    private Notification createNotificationForWrapper(AICallRecorderWrapper wrapper, int notificationId) {
        Intent homeIntent = new Intent(this, HomeActivity.class);
        PendingIntent pendingIntent = PendingIntent.getActivity(
                this, 0, homeIntent,
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ?
                        PendingIntent.FLAG_IMMUTABLE : PendingIntent.FLAG_UPDATE_CURRENT
        );

        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("TeleTalker AI Call Recording + Injection")
                .setContentText(createNotificationText(wrapper))
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE);

        // Add comprehensive AI status to notification
        if (wrapper.callInfo.aiEnabled) {
            builder.setSubText(getComprehensiveAIStatusText(wrapper));
        }

        // Add action buttons with AI and injection controls
        addNotificationActions(builder, wrapper, notificationId);

        return builder.build();
    }

    private String createNotificationText(AICallRecorderWrapper wrapper) {
        StringBuilder text = new StringBuilder();

        if (wrapper.callInfo.contactName != null && !wrapper.callInfo.contactName.equals("Unknown")) {
            text.append(wrapper.callInfo.contactName);
        } else if (wrapper.callInfo.phoneNumber != null) {
            text.append(wrapper.callInfo.phoneNumber);
        } else {
            text.append("Unknown caller");
        }

        switch (wrapper.state) {
            case NOT_STARTED:
                text.append(wrapper.callInfo.aiEnabled ? " - AI Initializing..." : " - Initializing...");
                break;
            case RECORDING:
                if (wrapper.isHolding) {
                    text.append(" - On hold");
                } else if (wrapper.isPaused) {
                    text.append(" - Paused");
                } else {
                    text.append(wrapper.callInfo.aiEnabled ? " - AI Recording..." : " - Recording...");
                }
                break;
            case FINALIZING:
                text.append(" - Finalizing...");
                break;
            case COMPLETED:
                text.append(" - Completed");
                break;
        }

        return text.toString();
    }

    private String getComprehensiveAIStatusText(AICallRecorderWrapper wrapper) {
        if (!wrapper.callInfo.aiEnabled) {
            return "AI Disabled";
        }

        StringBuilder status = new StringBuilder();

        if (wrapper.isAIResponding) {
            status.append("🤖 AI Speaking");
            if (wrapper.isAudioInjectionActive) {
                status.append(" & Injecting (").append(wrapper.audioInjectionMethod).append(")");
            }
        } else if (wrapper.isAIConnected) {
            status.append("🤖 AI Active");
            if (wrapper.isAudioInjectionActive) {
                status.append(" + 🎧 Injecting (").append(wrapper.audioInjectionMethod).append(")");
            }
        } else {
            status.append("🤖 AI Connecting...");
        }

        // Add injection stats if active
        if (wrapper.isAudioInjectionActive && wrapper.injectedChunks > 0) {
            status.append(" - ").append(wrapper.injectedChunks).append(" chunks");
        }

        return status.toString();
    }

    private void addNotificationActions(NotificationCompat.Builder builder, AICallRecorderWrapper wrapper, int notificationId) {
        // Standard recording actions
        if (wrapper.state == AICallRecorderWrapper.State.RECORDING && !wrapper.isHolding) {
            if (wrapper.isPaused) {
                Intent resumeIntent = createActionIntent(notificationId, ACTION_RESUME);
                PendingIntent resumePendingIntent = PendingIntent.getService(
                        this, notificationId * 10 + 1, resumeIntent,
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ?
                                PendingIntent.FLAG_IMMUTABLE : PendingIntent.FLAG_UPDATE_CURRENT);
                builder.addAction(android.R.drawable.ic_media_play, "Resume", resumePendingIntent);
            } else {
                Intent pauseIntent = createActionIntent(notificationId, ACTION_PAUSE);
                PendingIntent pausePendingIntent = PendingIntent.getService(
                        this, notificationId * 10 + 2, pauseIntent,
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ?
                                PendingIntent.FLAG_IMMUTABLE : PendingIntent.FLAG_UPDATE_CURRENT);
                builder.addAction(android.R.drawable.ic_media_pause, "Pause", pausePendingIntent);
            }
        }

        // AI toggle action
        if (wrapper.state == AICallRecorderWrapper.State.RECORDING) {
            String aiActionText = wrapper.callInfo.aiEnabled ? "Disable AI" : "Enable AI";
            Intent toggleAIIntent = createActionIntent(notificationId, ACTION_TOGGLE_AI);
            PendingIntent toggleAIPendingIntent = PendingIntent.getService(
                    this, notificationId * 10 + 5, toggleAIIntent,
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ?
                            PendingIntent.FLAG_IMMUTABLE : PendingIntent.FLAG_UPDATE_CURRENT);
            builder.addAction(android.R.drawable.ic_menu_manage, aiActionText, toggleAIPendingIntent);

            // Audio injection toggle action
            String injectionActionText = wrapper.callInfo.injectionEnabled ? "Stop Injection" : "Start Injection";
            Intent toggleInjectionIntent = createActionIntent(notificationId, ACTION_TOGGLE_INJECTION);
            PendingIntent toggleInjectionPendingIntent = PendingIntent.getService(
                    this, notificationId * 10 + 6, toggleInjectionIntent,
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ?
                            PendingIntent.FLAG_IMMUTABLE : PendingIntent.FLAG_UPDATE_CURRENT);
            builder.addAction(android.R.drawable.ic_menu_send, injectionActionText, toggleInjectionPendingIntent);
        }

        // Delete/restore actions
        if (wrapper.state == AICallRecorderWrapper.State.RECORDING || wrapper.state == AICallRecorderWrapper.State.NOT_STARTED) {
            if (wrapper.keepState == AICallRecorderWrapper.KeepState.KEEP) {
                Intent deleteIntent = createActionIntent(notificationId, ACTION_DELETE);
                PendingIntent deletePendingIntent = PendingIntent.getService(
                        this, notificationId * 10 + 3, deleteIntent,
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ?
                                PendingIntent.FLAG_IMMUTABLE : PendingIntent.FLAG_UPDATE_CURRENT);
                builder.addAction(android.R.drawable.ic_menu_delete, "Delete", deletePendingIntent);
            } else {
                Intent restoreIntent = createActionIntent(notificationId, ACTION_RESTORE);
                PendingIntent restorePendingIntent = PendingIntent.getService(
                        this, notificationId * 10 + 4, restoreIntent,
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ?
                                PendingIntent.FLAG_IMMUTABLE : PendingIntent.FLAG_UPDATE_CURRENT);
                builder.addAction(android.R.drawable.ic_menu_revert, "Restore", restorePendingIntent);
            }
        }
    }

    private Intent createActionIntent(int notificationId, String action) {
        Intent intent = new Intent(this, CallDetector.class);
        intent.setAction(action);
        intent.setData(Uri.fromParts("notification", String.valueOf(notificationId), null));
        intent.putExtra(EXTRA_TOKEN, token);
        intent.putExtra(EXTRA_NOTIFICATION_ID, notificationId);
        return intent;
    }

    // ===== UTILITY METHODS =====

    @RequiresApi(api = Build.VERSION_CODES.Q)
    private void extractCallDetails(Call call, CallInfo callInfo) {
        if (call.getDetails().getHandle() != null) {
            callInfo.phoneNumber = call.getDetails().getHandle().getSchemeSpecificPart();
        }

        if (call.getDetails().getGatewayInfo() != null) {
            callInfo.phoneNumber = call.getDetails().getGatewayInfo()
                    .getOriginalAddress().getSchemeSpecificPart();
        }

        callInfo.contactName = getContactName(callInfo.phoneNumber);

        int callDirection = call.getDetails().getCallDirection();
        if (callDirection == Call.Details.DIRECTION_INCOMING) {
            callInfo.direction = "in";
        } else if (callDirection == Call.Details.DIRECTION_OUTGOING) {
            callInfo.direction = "out";
        }

        if (call.getDetails().hasProperty(Call.Details.PROPERTY_CONFERENCE)) {
            callInfo.direction = "conference";
        }
    }

    private String generateRecordingFilename(CallInfo callInfo) {
        SimpleDateFormat dateFormat = new SimpleDateFormat("yyyyMMdd_HHmmss.SSS", Locale.getDefault());
        String timestamp = dateFormat.format(new Date(callInfo.callStartTime));

        StringBuilder filename = new StringBuilder(timestamp);

        // Add AI prefix if enabled
        if (callInfo.aiEnabled) {
            filename.append("_AI");
            if (callInfo.injectionEnabled) {
                filename.append("_INJECT");
            }
        }

        if (callInfo.direction != null) {
            filename.append("_").append(callInfo.direction);
        }

        if (callInfo.phoneNumber != null && !callInfo.phoneNumber.isEmpty()) {
            String cleanNumber = callInfo.phoneNumber.replaceAll("[^\\d+]", "");
            filename.append("_").append(cleanNumber);
        }

        if (callInfo.contactName != null && !callInfo.contactName.equals("Unknown")) {
            String cleanName = callInfo.contactName.replaceAll("[^\\w\\s]", "").replaceAll("\\s+", "_");
            if (!cleanName.isEmpty()) {
                filename.append("_").append(cleanName);
            }
        }

        filename.append(".wav");
        return filename.toString();
    }

    @SuppressLint("Range")
    private String getContactName(String phoneNumber) {
        if (phoneNumber == null || phoneNumber.trim().isEmpty()) {
            return "Unknown";
        }

        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS)
                != PackageManager.PERMISSION_GRANTED) {
            return "Unknown";
        }

        try {
            Uri uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                    Uri.encode(phoneNumber));

            try (Cursor cursor = getContentResolver().query(uri,
                    new String[]{ContactsContract.PhoneLookup.DISPLAY_NAME}, null, null, null)) {

                if (cursor != null && cursor.moveToFirst()) {
                    String contactName = cursor.getString(cursor.getColumnIndex(ContactsContract.PhoneLookup.DISPLAY_NAME));
                    return contactName != null ? contactName : "Unknown";
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Error getting contact name: " + e.getMessage());
        }

        return "Unknown";
    }

    private void saveCallToDatabase(CallInfo callInfo) {
        if (callInfo == null) return;

        String callDuration = "";
        if (callInfo.callAnswerTime > 0) {
            long duration = System.currentTimeMillis() - callInfo.callAnswerTime;
            callDuration = formatDuration(duration);
        }

        String callType = "Call";
        if (callInfo.aiEnabled) {
            callType = "AI Call";
            if (callInfo.injectionEnabled) {
                callType += " + Injection";
            }
        }

        CallEntity callEntity = new CallEntity(
                callInfo.phoneNumber != null ? callInfo.phoneNumber : "",
                callInfo.contactName != null ? callInfo.contactName : "Unknown",
                callType,
                callInfo.direction != null ? callInfo.direction : "Unknown",
                callDuration,
                convertTimestampToReadableTime(callInfo.callStartTime),
                callInfo.recordingFile,
                callInfo.isRecorded
        );

        Log.d(TAG, "💾 Saving AI call with injection to database: " + callEntity.toString());

        Executors.newSingleThreadExecutor().execute(() -> {
            try {
                CallDatabase.getInstance(getApplicationContext()).callDao().insertCall(callEntity);
                Log.d(TAG, "✅ AI call with injection saved to database successfully");
            } catch (Exception e) {
                Log.e(TAG, "❌ Failed to save AI call to database: " + e.getMessage());
            }
        });
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "TeleTalker AI Call Recording + Audio Injection",
                    NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription("AI-enhanced call recording service with real-time audio injection into calls");
            channel.setShowBadge(false);
            channel.setSound(null, null);

            if (notificationManager != null) {
                notificationManager.createNotificationChannel(channel);
            }
        }
    }

    private void acquireWakeLock() {
        PowerManager powerManager = (PowerManager) getSystemService(POWER_SERVICE);
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                "TeleTalker:AICallRecordingWithInjection");
        wakeLock.acquire(10 * 60 * 1000L);
    }

    private boolean hasRecordAudioPermission() {
        return ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    private String getCallInfo(Call call) {
        if (call == null || call.getDetails() == null) return "Unknown";

        String number = "Unknown";
        if (call.getDetails().getHandle() != null) {
            number = call.getDetails().getHandle().getSchemeSpecificPart();
        }

        return number + " (" + getCallStateString(call.getState()) + ")";
    }

    private String getCallStateString(int state) {
        switch (state) {
            case Call.STATE_NEW:
                return "NEW";
            case Call.STATE_RINGING:
                return "RINGING";
            case Call.STATE_DIALING:
                return "DIALING";
            case Call.STATE_ACTIVE:
                return "ACTIVE";
            case Call.STATE_HOLDING:
                return "HOLDING";
            case Call.STATE_DISCONNECTED:
                return "DISCONNECTED";
            default:
                return "UNKNOWN(" + state + ")";
        }
    }

    @SuppressLint("DefaultLocale")
    private String formatDuration(long millis) {
        long seconds = (millis / 1000) % 60;
        long minutes = (millis / (1000 * 60)) % 60;
        long hours = (millis / (1000 * 60 * 60)) % 24;

        if (hours > 0) {
            return String.format("%02d:%02d:%02d", hours, minutes, seconds);
        } else {
            return String.format("%02d:%02d", minutes, seconds);
        }
    }

    private String convertTimestampToReadableTime(long timestamp) {
        Date date = new Date(timestamp);
        SimpleDateFormat sdf = new SimpleDateFormat("dd MMM hh:mm a", Locale.getDefault());
        return sdf.format(date);
    }

    private int generateNotificationId() {
        return (int) (System.currentTimeMillis() & 0xFFFFFF);
    }

    // Public methods for external AI configuration
    public boolean isAIEnabled() {
        return isAIEnabled;
    }

    public AICallRecorderRefactored.AIMode getCurrentAIMode() {
        return currentAIMode;
    }

    public boolean hasAICredentials() {
        return elevenLabsApiKey != null && agentId != null;
    }

    public boolean isInjectionEnabled() {
        return isInjectionEnabled;
    }

    public void testAIConfiguration() {
        Log.d(TAG, "🧪 TESTING AI CONFIGURATION WITH INJECTION");
        if (elevenLabsApiKey != null && agentId != null) {
            AICallRecorderRefactored testRecorder = new AICallRecorderRefactored(this);
            testRecorder.setElevenLabsConfig(elevenLabsApiKey, agentId);
            testRecorder.setAIMode(currentAIMode);
            Log.d(TAG, "✅ AI configuration with injection test completed");
        } else {
            Log.w(TAG, "⚠️ AI configuration incomplete - missing credentials");
        }
    }

    @Override
    public void onDestroy() {
        Log.d(TAG, "🛑 TeleTalker AI InCall Service with Injection destroyed");

        isServiceRunning = false;
        // Stop all active AI recordings with injection
        for (AICallRecorderWrapper wrapper : callsToRecorders.values()) {
            if (wrapper.recorder.isRecording()) {
                wrapper.recorder.stopRecording();
                wrapper.recorder.cleanup();
            }
        }

        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }

        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        Log.d(TAG, "🔗 InCallService onBind - Waiting for calls...");
        return super.onBind(intent);
    }

    @Override
    public boolean onUnbind(Intent intent) {
        Log.d(TAG, "🔗 TeleTalker AI InCall Service with Injection unbound");
        return super.onUnbind(intent);
    }
}