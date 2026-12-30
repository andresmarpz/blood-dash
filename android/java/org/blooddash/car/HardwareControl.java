package org.blooddash.car;

import android.app.Activity;
import android.app.AlarmManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.media.audiofx.Equalizer;
import android.media.audiofx.LoudnessEnhancer;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.Window;
import android.view.WindowManager;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * NWD hardware integration: MCU audio/EQ, LCD backlight & picture controls,
 * car/reverse-camera preferences, steering-wheel keys and video app launcher.
 */
public class HardwareControl {
    public interface Listener {
        void onMediaNext();
        void onMediaPrevious();
        void onMediaPlayPause();
        void onMediaPlay();
        void onMediaPause();
        void onHardwareKey(int keyCode, int keyType);
        void onVolumeUp();
        void onVolumeDown();
        void onMuteToggle();
        void onVoiceDial();
        void onStatusMessage(String message);
        void onWakeRequested();
        void onReverseStateChanged(boolean active);
        void onVolumeChanged(int pct, boolean muted, boolean rebaseScv);
        void onScreenOffChanged(boolean off);
        void onBrightnessChanged(int pct);
        void onClockStateChanged();
        void onHeadlightsChanged(boolean on);
        void onTripDataChanged();
        void onAccOn(boolean resumeBluetooth);
        void onAccOff();
    }

    private static final String TAG = "BloodDash";
    private static final String PREFS_NAME = "blood_dash_hardware";

    public static final int CMD_SET_DATETIME = 5301;
    public static final int CMD_SET_TIMEZONE = 5302;
    public static final int CMD_SET_SHORTCUTS = 5400;
    public static final int CMD_SET_KEYMAP = 5701;

    public static final String ACTION_CHANGE_SOURCE = "com.nwd.action.ACTION_CHANGE_SOURCE";
    public static final String ACTION_BACKCAR_START = "com.zjinnova.zlink.action.BACKCAR_START";
    public static final String ACTION_BACKCAR_STOP = "com.zjinnova.zlink.action.BACKCAR_STOP";
    public static final int AUDIO_SOURCE_COUNT = 5;
    public static final String DEFAULT_KEYMAP = "9,8,7,3,6,2,1,9,9";

    public static final String ACTION_SET_DISPLAY = "com.nwd.ACTION_SET_DISYPLAY";
    public static final String ACTION_SET_BACKLIGHT_SWITCH = "com.nwd.action.ACTION_SET_BACKLIGHT_SWITCH";
    public static final String ACTION_KEY_VALUE = "com.nwd.action.ACTION_KEY_VALUE";
    public static final String ACTION_SET_MUTE = "com.nwd.action.ACTION_SET_MUTE";
    public static final String ACTION_SETTING_SERVICE = "com.nwd.setting.service.ACTION_SETTING_SERVICE";
    public static final String ACTION_MCU_STATE_CHANGE = "com.nwd.action.ACTION_MCU_STATE_CHANGE";
    public static final String ACTION_BACKCAR_STATE_CHANGE = "com.nwd.action.ACTION_BACKCAR_STATE_CHANGE";
    public static final String ACTION_MUTE_STATE_CHANGE = "com.nwd.action.ACTION_MUTE_STATE_CHANGE";
    public static final String ACTION_VOLUME_STATE_CHANGE = "com.nwd.action.ACTION_VOLUME_STATE_CHANGE";
    public static final String ACTION_LIGHT_STATE_CHANGE = "com.nwd.action.ACTION_LIGHT_STATE_CHANGE";

    private static final String EXTRA_SELF = "extra_blood_dash_self";
    private static final String KEY_SYSTEM_LIGHT = "SYSTEM_LIGHT";

    private static final String SETTING_SERVICE_PKG = "com.nwd.setting.service";
    private static final String SETTING_FEATURE_STUB = "com.nwd.setting.service.SettingFeature$Stub";

    // NWD SettingConstant.AudioType verified in docs/protocols.md §3.2
    private static final int AUDIO_PARA_SYSTEM_VOLUME = 14;
    private static final int AUDIO_PARA_NAVI_VOLUME = 15;
    private static final int AUDIO_PARA_BT_VOLUME = 16;

    // Channel indices for setChannelVolume
    public static final int CHANNEL_MEDIA = 0;
    public static final int CHANNEL_NAV = 1;
    public static final int CHANNEL_BT = 2;
    public static final int CHANNEL_WAKE = 3;

    // Reverse audio modes for setReverseAudioMode
    public static final int REVERSE_AUDIO_MUTE = 0;
    public static final int REVERSE_AUDIO_LOWER = 1;
    public static final int REVERSE_AUDIO_KEEP = 2;

    // Volume HUD positions matching Blood `VolumeHudPosition`
    public static final int VOLUME_HUD_TOP = 0;
    public static final int VOLUME_HUD_LEFT = 1;
    public static final int VOLUME_HUD_RIGHT = 2;

    // SharedPreferences keys
    private static final String PREF_VOL_PREFIX = "vol_ch_";
    private static final String PREF_EQ_BAND_PREFIX = "eq_band_";
    private static final String PREF_EQ_PRESET = "eq_preset";
    private static final String PREF_LOUDNESS = "loudness";
    private static final String PREF_BALANCE = "balance";
    private static final String PREF_FADER = "fader";
    private static final String PREF_DAY_BRIGHTNESS = "day_brightness";
    private static final String PREF_NIGHT_BRIGHTNESS = "night_brightness";
    private static final String PREF_HEADLIGHT_AUTO_DIM = "headlight_auto_dim";
    private static final String PREF_PICTURE_PRESET = "picture_preset";
    private static final String PREF_CONTRAST = "display_contrast";
    private static final String PREF_SATURATION = "display_saturation";
    private static final String PREF_NIGHT_DIM = "night_dim";
    private static final String PREF_AUTO_NIGHT_MODE = "auto_night_mode";
    private static final String PREF_NIGHT_TINT_MODE = "night_tint_mode";
    private static final String PREF_NIGHT_TINT_AUTO = "night_tint_auto";
    private static final String PREF_AUTO_LAUNCH_CARPLAY = "auto_launch_carplay";
    private static final String PREF_ALLOW_DRIVING_VIDEO = "allow_driving_video";
    private static final String PREF_TOUCH_KEY_BEEP = "touch_key_beep";
    private static final String PREF_QUICK_WAKE = "quick_wake";
    private static final String PREF_AUTO_RECONNECT = "auto_reconnect";
    private static final String PREF_REVERSE_AUDIO_MODE = "reverse_audio_mode";
    private static final String PREF_REVERSE_MIRROR = "reverse_mirror";
    private static final String PREF_REVERSE_AUTO_SWITCH = "reverse_auto_switch";
    private static final String PREF_VOLUME_HUD_POS = "volume_hud_pos";
    private static final String PREF_CLOCK_24H = "clock_24h";
    private static final String PREF_UNIT_IMPERIAL = "unit_imperial";
    private static final String PREF_TEMP_FAHRENHEIT = "temp_fahrenheit";
    private static final String PREF_AUTO_TIME = "auto_time";
    private static final String PREF_AUTO_TIMEZONE = "auto_timezone";
    private static final String PREF_GPS_RTC_SYNC = "gps_rtc_sync";
    private static final String PREF_TIMEZONE_OVERRIDE = "timezone_override";
    private static final String PREF_SCV_LEVEL = "scv_level";
    private static final String PREF_BT_AUTO_RESUME = "bt_auto_resume";
    private static final String PREF_SPEED_ALERT_KMH = "speed_alert_kmh";
    private static final String PREF_MOTION_LOCK = "motion_lock_enabled";
    private static final String PREF_SHORTCUTS = "cockpit_shortcuts";
    private static final String PREF_KEYMAP = "steering_keymap";
    private static final String PREF_AUDIO_SOURCE = "audio_source";
    private static final String PREF_RETURN_PILL = "return_pill_enabled";
    private static final String PREF_AUTO_ZRAM = "auto_zram_enabled";
    private static final int[] SPEED_ALERT_CHOICES_KMH = {0, 60, 80, 100, 120};
    public static final String DEFAULT_SHORTCUTS = "0,1,2,3,4|0,1,2,3";
    private static final String PREF_ACC_OFF_EPOCH_MS = "acc_off_epoch_ms";
    private static final String PREF_ACC_OFF_WAS_PLAYING = "acc_off_was_playing";
    private static final String PREF_ACTIVE_TRIP_KM = "active_trip_km";
    private static final String PREF_ACTIVE_TRIP_MIN = "active_trip_min";
    private static final String PREF_ACTIVE_TRIP_AVG = "active_trip_avg";
    private static final String PREF_ACTIVE_TRIP_MAX = "active_trip_max";
    private static final String PREF_ACTIVE_TRIP_START_EPOCH_SEC = "active_trip_start_epoch_sec";
    private static final String PREF_ACTIVE_TRIP_ELAPSED_MS = "active_trip_elapsed_ms";
    private static final String PREF_TRIP_HISTORY = "trip_history";
    private static final String PREF_TRIP_NEXT_ID = "trip_next_id";
    private static final String PREF_PARKED_VALID = "parked_valid";
    private static final String PREF_PARKED_LAT_E5 = "parked_lat_e5";
    private static final String PREF_PARKED_LON_E5 = "parked_lon_e5";
    private static final String PREF_PARKED_EPOCH_SEC = "parked_epoch_sec";
    private static final String PREF_PARKED_TIME_LABEL = "parked_time_label";

    private static final float GPS_SYNC_MAX_ACCURACY_M = 50f;
    private static final long GPS_SYNC_MIN_VALID_UTC_MS = 1700000000000L;
    private static final long GPS_SYNC_MIN_DRIFT_MS = 5000L;
    private static final long GPS_SYNC_RETRY_INTERVAL_MS = 30L * 60L * 1000L;
    private static final String TIMEZONE_ID_PATTERN = "^[A-Za-z0-9_+/-]+$";

    private static final int KEY_MUTE = 2;
    private static final int KEY_NEXT = 5;
    private static final int KEY_PREVIOUS = 6;
    private static final int KEY_PLAY = 7;
    private static final int KEY_VOL_UP = 14;
    private static final int KEY_VOL_DOWN = 15;
    private static final int KEY_SEEK_INCREASE = 16;
    private static final int KEY_SEEK_DECREASE = 17;
    private static final int KEY_PLAY_HARD = -108;
    private static final int KEY_PAUSE_HARD = -107;
    private static final int KEY_START_SIRI = -105;

    private static final int NWD_MAX_VOLUME = 30;
    private static final int EQ_MIN_DB = -12;
    private static final int EQ_MAX_DB = 12;
    private static final int EQ_PRESET_MAX = 8;
    private static final int PICTURE_PRESET_MAX = 2;
    private static final int STAGE_MIN = -7;
    private static final int STAGE_MAX = 7;
    private static final int MAX_CLAMP_STEPS = 40;
    private static final long ACC_TRIP_CONTINUITY_MS = 30L * 60L * 1000L;
    private static final long SCV_SYNC_TOLERANCE_MS = 400L;
    private static final int SCV_SYNC_TOLERANCE_PCT = 4;
    private static final float TRIP_ARCHIVE_MIN_KM = 0.2f;
    private static final int TRIP_ARCHIVE_MIN_MINUTES = 2;
    private static final int TRIP_HISTORY_MAX = 15;

    // Defaults mirror Blood `DashModel` so fresh installs never clobber UI defaults.
    private static final int[] DEFAULT_EQ_BANDS = {6, -3, 3};
    private static final int DEFAULT_BALANCE = -2;
    private static final int DEFAULT_FADER = 3;
    private static final float[] DEFAULT_CHANNEL_VOLUMES = {0.42f, 0.54f, 0.66f, 0.30f};
    private static final float DEFAULT_DAY_BRIGHTNESS = 0.86f;
    private static final float DEFAULT_NIGHT_BRIGHTNESS = 0.28f;
    private static final int DEFAULT_CONTRAST = 52;
    private static final int DEFAULT_SATURATION = 48;

    private static final String[] VIDEO_APP_PACKAGES = {
            "com.teamsmart.videomanager.tv",
            "com.liskovsoft.smarttubetv.beta",
            "com.liskovsoft.smarttubetv",
            "com.google.android.youtube",
            "org.schabi.newpipe"
    };

    private final Activity activity;
    private final Context context;
    private final SharedPreferences prefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Listener listener;
    private boolean nwdHardware = false;
    private int lastNwdVolume = -1;
    private float lastWindowBrightness = 0.8f;
    private boolean screenOff = false;
    private boolean released = false;
    private boolean reverseActive = false;
    private int reverseSavedVolume = -1;
    private boolean reverseSavedMuted = false;
    private boolean reverseMuteApplied = false;
    private boolean reverseLowerApplied = false;
    private Runnable volumeClampRunnable;
    private int lastSyncedVolumePct = -1;
    private boolean lastSyncedMuted = false;
    private boolean manualTimeSet = false;
    private boolean gpsSyncInFlight = false;
    private boolean gpsSyncSucceeded = false;
    private long lastGpsSyncAttemptElapsed = -1L;
    private ContentObserver headlightObserver;
    private GpsMonitor gpsMonitor;
    private BluetoothBridge bluetoothBridge;
    private int scvAppliedPct = -1;
    private long scvAppliedElapsedMs = -1L;
    private boolean scvApplying = false;
    private boolean callActive = false;
    private ToneGenerator speedAlertTone = null;
    private SystemHealthBridge healthBridge;

    private Object settingFeature = null;
    private boolean settingServiceBound = false;
    private boolean settingServiceBinding = false;
    private boolean cameraPeekActive = false;
    private Equalizer fallbackEq = null;
    private LoudnessEnhancer fallbackLoudness = null;

    private final ServiceConnection settingServiceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            settingServiceBinding = false;
            // Avoid raw Binder.transact with unverified transaction codes; use Stub reflection when present.
            try {
                Class<?> stub = Class.forName(SETTING_FEATURE_STUB);
                Method asInterface = stub.getMethod("asInterface", IBinder.class);
                settingFeature = asInterface.invoke(null, service);
            } catch (Throwable t) {
                settingFeature = null;
                Log.d(TAG, "SettingFeature stub unavailable, using broadcast/fallback paths: " + t.getMessage());
            }
            if (settingFeature != null) {
                releaseFallbackAudioEffects();
            } else {
                applyFallbackAudioEffects();
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            settingFeature = null;
            settingServiceBinding = false;
            applyFallbackAudioEffects();
        }
    };

    private final BroadcastReceiver keyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            if (intent == null) return;
            if (!ACTION_KEY_VALUE.equals(intent.getAction())) return;
            if (intent.getBooleanExtra(EXTRA_SELF, false)) return;
            int key = readKeyValue(intent);
            int type = readKeyType(intent);
            handleHardwareKey(key, type);
        }
    };

    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String action = intent.getAction();
            if (ACTION_MCU_STATE_CHANGE.equals(action)) {
                int state = readIntExtra(intent, "extra_mcu_state", -1);
                if (state == 1) {
                    cancelVolumeClamp();
                    if (screenOff) {
                        setScreenOff(false);
                    }
                    enforceWakeVolumeCap();
                    handleAccOn(false);
                } else if (state == 3) {
                    cancelVolumeClamp();
                    handleAccOff();
                    flushPrefsAndBlackout();
                }
            } else if (ACTION_BACKCAR_STATE_CHANGE.equals(action)) {
                int state = readIntExtra(intent, "extra_backcar_state", -1);
                if (state == 1) {
                    handleReverseEngage();
                } else if (state == 0) {
                    handleReverseExit();
                }
            } else if (ACTION_MUTE_STATE_CHANGE.equals(action)) {
                int muteState = readIntExtra(intent, "extra_mute_state", -1);
                if (muteState >= 0) {
                    syncExternalMute(muteState != 0);
                }
            } else if (ACTION_VOLUME_STATE_CHANGE.equals(action)) {
                syncExternalVolume();
            } else if (ACTION_LIGHT_STATE_CHANGE.equals(action)) {
                int light = readIntExtra(intent, "extra_light_state", readHeadlightState() ? 1 : 0);
                applyHeadlightAutoDim(light != 0);
            }
        }
    };

    public HardwareControl(Activity activity) {
        this.activity = activity;
        this.context = activity.getApplicationContext();
        this.prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        this.nwdHardware = detectNwdHardware();
        this.lastNwdVolume = Math.round(getChannelVolume(CHANNEL_MEDIA) * NWD_MAX_VOLUME);
        this.lastWindowBrightness = isNightDimEnabled() ? getNightBrightness() : getDayBrightness();
        IntentFilter filter = new IntentFilter(ACTION_KEY_VALUE);
        try {
            context.registerReceiver(keyReceiver, filter);
        } catch (Exception e) {
            Log.w(TAG, "Unable to register key receiver: " + e.getMessage());
        }
        IntentFilter stateFilter = new IntentFilter();
        stateFilter.addAction(ACTION_MCU_STATE_CHANGE);
        stateFilter.addAction(ACTION_BACKCAR_STATE_CHANGE);
        stateFilter.addAction(ACTION_MUTE_STATE_CHANGE);
        stateFilter.addAction(ACTION_VOLUME_STATE_CHANGE);
        stateFilter.addAction(ACTION_LIGHT_STATE_CHANGE);
        try {
            context.registerReceiver(stateReceiver, stateFilter);
        } catch (Exception e) {
            Log.w(TAG, "Unable to register hardware state receiver: " + e.getMessage());
        }
        headlightObserver = new ContentObserver(mainHandler) {
            @Override
            public void onChange(boolean selfChange) {
                if (!released) {
                    applyHeadlightAutoDim(readHeadlightState());
                }
            }
        };
        try {
            context.getContentResolver().registerContentObserver(
                    Settings.System.getUriFor(KEY_SYSTEM_LIGHT), false, headlightObserver);
        } catch (Exception e) {
            Log.w(TAG, "Unable to observe headlight state: " + e.getMessage());
        }
        lastSyncedVolumePct = getMediaVolumePct();
        lastSyncedMuted = isMuted();
        bindSettingService();
    }

    private static int readIntExtra(Intent intent, String key, int fallback) {
        Bundle extras = intent.getExtras();
        if (extras != null) {
            Object raw = extras.get(key);
            if (raw instanceof Byte) return ((Byte) raw).intValue();
            if (raw instanceof Integer) return ((Integer) raw).intValue();
            if (raw instanceof Short) return ((Short) raw).intValue();
            if (raw instanceof Boolean) return ((Boolean) raw) ? 1 : 0;
            if (raw instanceof String) {
                try {
                    return Integer.parseInt(((String) raw).trim());
                } catch (Exception ignored) {
                }
            }
        }
        int value = intent.getIntExtra(key, Integer.MIN_VALUE);
        if (value != Integer.MIN_VALUE) return value;
        return fallback;
    }

    private void bindSettingService() {
        settingServiceBinding = false;
        if (!isPackageInstalled(SETTING_SERVICE_PKG)) {
            applyFallbackAudioEffects();
            return;
        }
        try {
            Intent intent = new Intent(ACTION_SETTING_SERVICE);
            intent.setPackage(SETTING_SERVICE_PKG);
            settingServiceBound = context.bindService(intent, settingServiceConnection, Context.BIND_AUTO_CREATE);
            settingServiceBinding = settingServiceBound;
            if (!settingServiceBinding) {
                applyFallbackAudioEffects();
            }
        } catch (Exception e) {
            settingServiceBound = false;
            settingServiceBinding = false;
            Log.w(TAG, "Unable to bind setting service: " + e.getMessage());
            applyFallbackAudioEffects();
        }
    }

    private boolean invokeSettingFeature(String methodName, Class<?>[] paramTypes, Object... args) {
        Object feature = settingFeature;
        if (feature == null) return false;
        try {
            Method m = feature.getClass().getMethod(methodName, paramTypes);
            m.invoke(feature, args);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void setHealthBridge(SystemHealthBridge healthBridge) {
        this.healthBridge = healthBridge;
    }

    private static int readKeyValue(Intent intent) {
        Bundle extras = intent.getExtras();
        if (extras != null) {
            Object raw = extras.get("extra_key_value");
            if (raw instanceof Byte) return ((Byte) raw).intValue();
            if (raw instanceof Integer) return ((Integer) raw).intValue();
            if (raw instanceof Short) return ((Short) raw).intValue();
        }
        return intent.getByteExtra("extra_key_value", (byte) 0);
    }

    private static int readKeyType(Intent intent) {
        Bundle extras = intent.getExtras();
        if (extras != null) {
            Object raw = extras.get("extra_key_type");
            if (raw instanceof Byte) return ((Byte) raw).intValue();
            if (raw instanceof Integer) return ((Integer) raw).intValue();
            if (raw instanceof Short) return ((Short) raw).intValue();
        }
        return intent.getByteExtra("extra_key_type", (byte) 0);
    }

    private void handleHardwareKey(int key, int type) {
        Listener l = listener;
        if (l == null) return;
        l.onHardwareKey(key, type);
        if (screenOff) {
            setScreenOff(false);
            l.onWakeRequested();
            return;
        }
        switch (key) {
            case KEY_NEXT:
            case KEY_SEEK_INCREASE:
                l.onMediaNext();
                break;
            case KEY_PREVIOUS:
            case KEY_SEEK_DECREASE:
                l.onMediaPrevious();
                break;
            case KEY_PLAY:
                l.onMediaPlayPause();
                break;
            case KEY_PLAY_HARD:
                l.onMediaPlay();
                break;
            case KEY_PAUSE_HARD:
                l.onMediaPause();
                break;
            case KEY_MUTE:
                l.onMuteToggle();
                break;
            case KEY_VOL_UP:
                l.onVolumeUp();
                break;
            case KEY_VOL_DOWN:
                l.onVolumeDown();
                break;
            case KEY_START_SIRI:
                l.onVoiceDial();
                break;
            default:
                break;
        }
    }

    // ---------------------------------------------------------------- volume

    public void setVolume(float fraction) {
        setChannelVolume(CHANNEL_MEDIA, fraction);
    }

    /**
     * Sets volume for a mixer channel using normalized fraction 0.0..1.0.
     * Channels: 0=Media(14), 1=Nav(15), 2=BT(16), 3=Wake (local pref).
     */
    public void setChannelVolume(int channel, float pct) {
        if (channel < CHANNEL_MEDIA || channel > CHANNEL_WAKE) return;
        float fraction = clamp01(pct);
        if (channel == CHANNEL_MEDIA) {
            scvAppliedPct = -1;
            scvAppliedElapsedMs = -1L;
        }
        prefs.edit().putFloat(PREF_VOL_PREFIX + channel, fraction).apply();

        int nwdValue = Math.round(fraction * NWD_MAX_VOLUME);
        int audioParamType = -1;
        int streamType = -1;
        switch (channel) {
            case CHANNEL_MEDIA:
                audioParamType = AUDIO_PARA_SYSTEM_VOLUME;
                streamType = AudioManager.STREAM_MUSIC;
                break;
            case CHANNEL_NAV:
                audioParamType = AUDIO_PARA_NAVI_VOLUME;
                streamType = AudioManager.STREAM_NOTIFICATION;
                break;
            case CHANNEL_BT:
                audioParamType = AUDIO_PARA_BT_VOLUME;
                streamType = AudioManager.STREAM_VOICE_CALL;
                invokeHardwareInt("setaudiolevel", nwdValue);
                break;
            case CHANNEL_WAKE:
            default:
                break;
        }

        if (streamType >= 0) {
            AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                int max = am.getStreamMaxVolume(streamType);
                int level = clamp(Math.round(max * fraction), 0, max);
                try {
                    if (channel == CHANNEL_MEDIA && level > 0 && am.isStreamMute(AudioManager.STREAM_MUSIC)) {
                        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0);
                        Intent muteIntent = new Intent(ACTION_SET_MUTE);
                        muteIntent.putExtra("extra_mute", false);
                        context.sendBroadcast(muteIntent);
                    }
                    am.setStreamVolume(streamType, level, 0);
                } catch (Exception ignored) {
                }
            }
        }

        boolean handledByBinder = false;
        if (audioParamType > 0) {
            handledByBinder = invokeSettingFeature(
                    "setAudioParam",
                    new Class<?>[]{int.class, int.class},
                    audioParamType,
                    nwdValue
            );
            if (handledByBinder && channel == CHANNEL_MEDIA) {
                lastNwdVolume = nwdValue;
            }
        }
        if (channel == CHANNEL_MEDIA && !handledByBinder) {
            sendNwdVolume(fraction);
        }
        if (channel == CHANNEL_MEDIA) {
            lastSyncedVolumePct = getMediaVolumePct();
            lastSyncedMuted = isMuted();
        }
    }

    /**
     * Applies a Blood-computed SCV output level to the media channel without
     * touching the driver's persisted base volume or showing the Volume HUD.
     */
    public void applyScvVolume(int pct) {
        int target = clamp(pct, 0, 100);
        scvApplying = true;
        try {
            AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                int level = clamp(Math.round(max * target / 100f), 0, max);
                try {
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, level, 0);
                } catch (Throwable ignored) {
                }
            }
            applyNwdVolume(Math.round(target * NWD_MAX_VOLUME / 100f));
        } catch (Throwable t) {
            Log.w(TAG, "SCV volume apply failed: " + t.getMessage());
        } finally {
            scvApplying = false;
        }
        int actualPct = getMediaVolumePct();
        scvAppliedPct = actualPct;
        scvAppliedElapsedMs = SystemClock.elapsedRealtime();
        lastSyncedVolumePct = actualPct;
        lastSyncedMuted = isMuted();
    }

    public float getChannelVolume(int channel) {
        float fallback = (channel >= CHANNEL_MEDIA && channel <= CHANNEL_WAKE)
                ? DEFAULT_CHANNEL_VOLUMES[channel]
                : DEFAULT_CHANNEL_VOLUMES[CHANNEL_MEDIA];
        return prefs.getFloat(PREF_VOL_PREFIX + channel, fallback);
    }

    /** Driver's persisted base media volume (without SCV boost). */
    public int getBaseMediaVolumePct() {
        return clamp(Math.round(getChannelVolume(CHANNEL_MEDIA) * 100f), 0, 100);
    }

    public int getMediaVolumePct() {
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am != null) {
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            if (max > 0) {
                int current = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                return clamp(Math.round((current * 100f) / max), 0, 100);
            }
        }
        return clamp(Math.round(getChannelVolume(CHANNEL_MEDIA) * 100f), 0, 100);
    }

    public boolean isMuted() {
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am != null) {
            try {
                return am.isStreamMute(AudioManager.STREAM_MUSIC);
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    public int adjustVolumeByStep(int direction) {
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return clamp(Math.round(getChannelVolume(CHANNEL_MEDIA) * 100f), 0, 100);
        if (direction != 0) {
            try {
                if (am.isStreamMute(AudioManager.STREAM_MUSIC)) {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0);
                    Intent muteIntent = new Intent(ACTION_SET_MUTE);
                    muteIntent.putExtra("extra_mute", false);
                    context.sendBroadcast(muteIntent);
                }
            } catch (Throwable ignored) {
            }
        }
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int current = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        int next = clamp(current + direction, 0, max);
        if (max > 0) {
            float fraction = (float) next / (float) max;
            if (next != current) {
                setVolume(fraction);
            }
            return clamp(Math.round(fraction * 100f), 0, 100);
        }
        return clamp(Math.round(getChannelVolume(CHANNEL_MEDIA) * 100f), 0, 100);
    }

    private void sendNwdVolume(float fraction) {
        if (!nwdHardware) return;
        int target = clamp(Math.round(fraction * NWD_MAX_VOLUME), 0, NWD_MAX_VOLUME);
        if (lastNwdVolume < 0) lastNwdVolume = target;
        int diff = target - lastNwdVolume;
        if (diff == 0) return;
        int key = diff > 0 ? KEY_VOL_UP : KEY_VOL_DOWN;
        int steps = Math.abs(diff);
        for (int i = 0; i < steps; i++) {
            Intent intent = new Intent(ACTION_KEY_VALUE);
            intent.putExtra("extra_key_value", (byte) key);
            intent.putExtra("extra_key_type", (byte) 0);
            intent.putExtra(EXTRA_SELF, true);
            context.sendBroadcast(intent);
        }
        lastNwdVolume = target;
    }

    public boolean toggleMute() {
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return false;
        boolean wasMuted = am.isStreamMute(AudioManager.STREAM_MUSIC);
        if (wasMuted) {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0);
        } else {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0);
        }
        boolean nowMuted = !wasMuted;
        if (!nowMuted && scvAppliedPct >= 0) {
            int basePct = getBaseMediaVolumePct();
            scvApplying = true;
            try {
                int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                if (max > 0) {
                    int level = clamp(Math.round(max * basePct / 100f), 0, max);
                    try {
                        am.setStreamVolume(AudioManager.STREAM_MUSIC, level, 0);
                    } catch (Throwable ignored) {
                    }
                    applyNwdVolume(Math.round(basePct * NWD_MAX_VOLUME / 100f));
                }
            } catch (Throwable ignored) {
            } finally {
                scvApplying = false;
            }
            scvAppliedPct = -1;
            scvAppliedElapsedMs = -1L;
        }
        broadcastSetMute(nowMuted);
        lastSyncedVolumePct = getMediaVolumePct();
        lastSyncedMuted = nowMuted;
        return nowMuted;
    }

    private void broadcastSetMute(boolean muted) {
        Intent intent = new Intent(ACTION_SET_MUTE);
        intent.putExtra("extra_mute", muted);
        context.sendBroadcast(intent);
    }

    // ---------------------------------------------------------------- eq & sound stage

    /** Sets a 3-band EQ level (0=Bass, 1=Mid, 2=Treble), clamped to -12..+12 dB. */
    public void setEqBand(int band, int db) {
        if (band < 0 || band > 2) return;
        int clamped = clamp(db, EQ_MIN_DB, EQ_MAX_DB);
        prefs.edit().putInt(PREF_EQ_BAND_PREFIX + band, clamped).apply();
        applyFallbackAudioEffects();
    }

    public int getEqBand(int band) {
        int fallback = (band >= 0 && band < DEFAULT_EQ_BANDS.length) ? DEFAULT_EQ_BANDS[band] : 0;
        return prefs.getInt(PREF_EQ_BAND_PREFIX + band, fallback);
    }

    /** Sets EQ preset index, clamped to 0..8. */
    public void setEqPreset(int presetIdx) {
        int clamped = clamp(presetIdx, 0, EQ_PRESET_MAX);
        prefs.edit().putInt(PREF_EQ_PRESET, clamped).apply();
    }

    public int getEqPreset() {
        return prefs.getInt(PREF_EQ_PRESET, 0);
    }

    /** Enables or disables loudness / heavy bass boost. */
    public void setLoudness(boolean enabled) {
        prefs.edit().putBoolean(PREF_LOUDNESS, enabled).apply();
        applyFallbackAudioEffects();
    }

    public boolean isLoudnessEnabled() {
        return prefs.getBoolean(PREF_LOUDNESS, true);
    }

    /** Sets 2D balance (left/right) and fader (front/rear), clamped to -7..+7 each. */
    public void setSoundStage(int balance, int fader) {
        int b = clamp(balance, STAGE_MIN, STAGE_MAX);
        int f = clamp(fader, STAGE_MIN, STAGE_MAX);
        prefs.edit()
                .putInt(PREF_BALANCE, b)
                .putInt(PREF_FADER, f)
                .apply();
    }

    public int getBalance() {
        return prefs.getInt(PREF_BALANCE, DEFAULT_BALANCE);
    }

    public int getFader() {
        return prefs.getInt(PREF_FADER, DEFAULT_FADER);
    }

    /** Applies real Android Equalizer + LoudnessEnhancer shaping only when SettingFeature Binder is absent. */
    private void applyFallbackAudioEffects() {
        if (released) return;
        if (settingFeature != null || settingServiceBinding) {
            releaseFallbackAudioEffects();
            return;
        }
        try {
            if (fallbackEq == null) {
                fallbackEq = new Equalizer(0, 0);
            }
            int bands = fallbackEq.getNumberOfBands();
            if (bands > 0) {
                short[] range = fallbackEq.getBandLevelRange();
                int min = range != null && range.length >= 2 ? range[0] : -1500;
                int max = range != null && range.length >= 2 ? range[1] : 1500;
                int bass = clamp(getEqBand(0), EQ_MIN_DB, EQ_MAX_DB);
                int mid = clamp(getEqBand(1), EQ_MIN_DB, EQ_MAX_DB);
                int treble = clamp(getEqBand(2), EQ_MIN_DB, EQ_MAX_DB);
                if (bands == 1) {
                    setFallbackBand(fallbackEq, bands, 0, mid, min, max);
                } else {
                    setFallbackBand(fallbackEq, bands, 0, bass, min, max);
                    setFallbackBand(fallbackEq, bands, bands / 2, mid, min, max);
                    setFallbackBand(fallbackEq, bands, bands - 1, treble, min, max);
                    if (bands >= 5) {
                        setFallbackBand(fallbackEq, bands, 1, bass, min, max);
                        setFallbackBand(fallbackEq, bands, bands - 2, treble, min, max);
                    }
                }
                fallbackEq.setEnabled(true);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Android Equalizer fallback unavailable: " + t.getMessage());
        }
        try {
            if (fallbackLoudness == null) {
                fallbackLoudness = new LoudnessEnhancer(0);
            }
            boolean loud = isLoudnessEnabled();
            fallbackLoudness.setTargetGain(loud ? 600 : 0);
            fallbackLoudness.setEnabled(loud);
        } catch (Throwable t) {
            Log.w(TAG, "Android LoudnessEnhancer fallback unavailable: " + t.getMessage());
        }
    }

    private void setFallbackBand(Equalizer eq, int bands, int band, int db, int min, int max) {
        if (eq == null || band < 0 || band >= bands) return;
        try {
            int level = clamp(db * 100, min, max);
            eq.setBandLevel((short) band, (short) level);
        } catch (Throwable ignored) {
        }
    }

    private void releaseFallbackAudioEffects() {
        if (fallbackEq != null) {
            try {
                fallbackEq.setEnabled(false);
            } catch (Throwable ignored) {
            }
            try {
                fallbackEq.release();
            } catch (Throwable ignored) {
            }
            fallbackEq = null;
        }
        if (fallbackLoudness != null) {
            try {
                fallbackLoudness.setEnabled(false);
            } catch (Throwable ignored) {
            }
            try {
                fallbackLoudness.release();
            } catch (Throwable ignored) {
            }
            fallbackLoudness = null;
        }
    }

    // ---------------------------------------------------------------- brightness & display

    public void setBrightness(float fraction) {
        float clamped = clamp01(fraction);
        lastWindowBrightness = clamped;
        boolean wasScreenOff = screenOff;
        screenOff = false;

        Window window = activity.getWindow();
        if (window != null) {
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.screenBrightness = clamped;
            window.setAttributes(lp);
        }

        int value = clamp(Math.round(clamped * 100f), 0, 100);
        applyBacklightBroadcast("brightness", value);
        putSystemInt("display_brightness", value);
        invokeHardwareInt("setLcdBrightness", value);
        Listener l = listener;
        if (l != null) {
            l.onBrightnessChanged(value);
            if (wasScreenOff) {
                l.onScreenOffChanged(false);
            }
        }
    }

    /** Sets day backlight brightness (normalized 0.0..1.0). */
    public void setDayBrightness(float pct) {
        float clamped = clamp01(pct);
        int value = clamp(Math.round(clamped * 100f), 0, 100);
        prefs.edit().putFloat(PREF_DAY_BRIGHTNESS, clamped).apply();
        putSystemInt("mcu_back_light_day", value);
        invokeSettingFeature("setDayBackLight", new Class<?>[]{int.class}, value);
        // Let Blood's computed effective brightness drive the panel whenever a
        // night/solar/headlight dim state is active instead of fighting it.
        if (!isDisplayDimmed()) {
            setBrightness(clamped);
        }
    }

    private boolean isDisplayDimmed() {
        if (isNightDimEnabled()) return true;
        if (isHeadlightAutoDimEnabled() && readHeadlightState()) return true;
        return getAutoNightMode() != 0;
    }

    public float getDayBrightness() {
        return prefs.getFloat(PREF_DAY_BRIGHTNESS, DEFAULT_DAY_BRIGHTNESS);
    }

    /** Sets night backlight brightness (normalized 0.0..1.0). */
    public void setNightBrightness(float pct) {
        float clamped = clamp01(pct);
        int value = clamp(Math.round(clamped * 100f), 0, 100);
        prefs.edit().putFloat(PREF_NIGHT_BRIGHTNESS, clamped).apply();
        putSystemInt("mcu_back_light_night", value);
    }

    public float getNightBrightness() {
        return prefs.getFloat(PREF_NIGHT_BRIGHTNESS, DEFAULT_NIGHT_BRIGHTNESS);
    }

    /** Persists night-dim toggle state; active brightness is updated via setBrightness. */
    public void setNightDim(boolean dim) {
        prefs.edit().putBoolean(PREF_NIGHT_DIM, dim).apply();
    }

    public boolean isNightDimEnabled() {
        return prefs.getBoolean(PREF_NIGHT_DIM, false);
    }

    /** Persists auto night dimming: 0=Off/Manual, 1=Solar, 2=Fixed 19:00-06:30. */
    public void setAutoNightMode(int mode) {
        prefs.edit().putInt(PREF_AUTO_NIGHT_MODE, clamp(mode, 0, 2)).apply();
    }

    public int getAutoNightMode() {
        return clamp(prefs.getInt(PREF_AUTO_NIGHT_MODE, 0), 0, 2);
    }

    /** Persists night color tint: 0=Neutral, 1=Warm 2700K, 2=Cockpit Red. */
    public void setNightTintMode(int mode) {
        prefs.edit().putInt(PREF_NIGHT_TINT_MODE, clamp(mode, 0, 2)).apply();
    }

    public int getNightTintMode() {
        return clamp(prefs.getInt(PREF_NIGHT_TINT_MODE, 0), 0, 2);
    }

    /** Persists whether night tint applies only while night dimming is active. */
    public void setNightTintAuto(boolean auto) {
        prefs.edit().putBoolean(PREF_NIGHT_TINT_AUTO, auto).apply();
    }

    public boolean isNightTintAutoEnabled() {
        return prefs.getBoolean(PREF_NIGHT_TINT_AUTO, true);
    }

    /** Persists picture preset index (0..2). */
    public void setPicturePreset(int presetIdx) {
        int clamped = clamp(presetIdx, 0, PICTURE_PRESET_MAX);
        prefs.edit().putInt(PREF_PICTURE_PRESET, clamped).apply();
    }

    public int getPicturePreset() {
        return prefs.getInt(PREF_PICTURE_PRESET, 0);
    }

    /** Toggles automatic dimming when headlights turn on (SYSTEM_LIGHT). */
    public void setHeadlightAutoDim(boolean enabled) {
        prefs.edit().putBoolean(PREF_HEADLIGHT_AUTO_DIM, enabled).apply();
        if (released) return;
        if (enabled) {
            applyHeadlightAutoDim(readHeadlightState());
            return;
        }
        boolean headlightsOn = readHeadlightState();
        Listener l = listener;
        if (l != null) {
            l.onHeadlightsChanged(headlightsOn);
        } else if (!screenOff && headlightsOn) {
            setBrightness(isNightDimEnabled() ? getNightBrightness() : getDayBrightness());
        }
    }

    public boolean isHeadlightAutoDimEnabled() {
        return prefs.getBoolean(PREF_HEADLIGHT_AUTO_DIM, true);
    }

    /** Sets display contrast and saturation percentages (0..100). */
    public void setPictureParams(int contrastPct, int saturationPct) {
        int contrast = clamp(contrastPct, 0, 100);
        int saturation = clamp(saturationPct, 0, 100);
        prefs.edit()
                .putInt(PREF_CONTRAST, contrast)
                .putInt(PREF_SATURATION, saturation)
                .apply();
        applyBacklightBroadcast("contrast", contrast);
        // Vendor firmware spells this extra key "satuation" (see docs/protocols.md §3.3).
        applyBacklightBroadcast("satuation", saturation);
        invokeHardwareInt("setLcdContrast", contrast);
    }

    public int getContrastPct() {
        return prefs.getInt(PREF_CONTRAST, DEFAULT_CONTRAST);
    }

    public int getSaturationPct() {
        return prefs.getInt(PREF_SATURATION, DEFAULT_SATURATION);
    }

    /** Switches panel backlight off (true) or back on (false). */
    public void setScreenOff(boolean off) {
        boolean changed = screenOff != off;
        screenOff = off;
        boolean backlightOn = !off;

        Window window = activity.getWindow();
        if (window != null) {
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.screenBrightness = off ? 0.0f : lastWindowBrightness;
            window.setAttributes(lp);
        }

        Intent intent = new Intent(ACTION_SET_BACKLIGHT_SWITCH);
        intent.putExtra("extra_backlight_switch", backlightOn);
        context.sendBroadcast(intent);

        putSystemInt("mcu_back_light_state", backlightOn ? 1 : 0);
        invokeSettingFeature("setBackLightSwitch", new Class<?>[]{boolean.class}, backlightOn);
        if (changed) {
            Listener l = listener;
            if (l != null) {
                l.onScreenOffChanged(off);
            }
        }
    }

    public boolean isScreenOff() {
        return screenOff;
    }

    /** Turns backlight off, pauses/mutes active audio, and attempts NWD standby/power-off. */
    public void shutDownUnit() {
        setScreenOff(true);

        final boolean wasMuted = isMuted();
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am != null) {
            if (am.isMusicActive()) {
                Listener l = listener;
                if (l != null) l.onMediaPause();
            }
            try {
                if (!wasMuted && !am.isStreamMute(AudioManager.STREAM_MUSIC)) {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0);
                    Intent muteIntent = new Intent(ACTION_SET_MUTE);
                    muteIntent.putExtra("extra_mute", true);
                    context.sendBroadcast(muteIntent);
                }
            } catch (Throwable ignored) {
            }
        }

        notifyStatus("Shutting down");
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = isEmulator() ? false : runShutdownCommand();
                if (!ok) {
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (released) return;
                            setScreenOff(false);
                            if (!wasMuted) {
                                AudioManager manager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
                                if (manager != null) {
                                    try {
                                        if (manager.isStreamMute(AudioManager.STREAM_MUSIC)) {
                                            manager.adjustStreamVolume(
                                                    AudioManager.STREAM_MUSIC,
                                                    AudioManager.ADJUST_UNMUTE,
                                                    0);
                                            broadcastSetMute(false);
                                        }
                                    } catch (Throwable ignored) {
                                    }
                                }
                            }
                            notifyStatus("Shutdown requires root");
                            Listener l = listener;
                            if (l != null) l.onWakeRequested();
                        }
                    });
                }
            }
        }, "unit-shutdown").start();
    }

    private void notifyStatus(String message) {
        Listener l = listener;
        if (l != null) l.onStatusMessage(message);
    }

    private void postStatus(final String message) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                notifyStatus(message);
            }
        });
    }

    private static boolean runShutdownCommand() {
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder("su", "-c", "svc power shutdown");
            pb.redirectErrorStream(true);
            process = pb.start();
            InputStream is = process.getInputStream();
            StringBuilder out = new StringBuilder();
            byte[] buf = new byte[256];
            long deadline = System.currentTimeMillis() + 5000L;
            while (System.currentTimeMillis() < deadline) {
                while (is.available() > 0) {
                    int n = is.read(buf);
                    if (n > 0 && out.length() < 1024) {
                        out.append(new String(buf, 0, n, "UTF-8"));
                    }
                }
                try {
                    int exit = process.exitValue();
                    String lower = out.toString().toLowerCase();
                    return exit == 0
                            && !lower.contains("permission denied")
                            && !lower.contains("operation not permitted")
                            && !lower.contains("not found")
                            && !lower.contains("failed");
                } catch (IllegalThreadStateException e) {
                    try {
                        Thread.sleep(50L);
                    } catch (InterruptedException ignored) {
                    }
                }
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (process != null) {
                try {
                    process.destroy();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static boolean isEmulator() {
        String fingerprint = Build.FINGERPRINT == null ? "" : Build.FINGERPRINT.toLowerCase();
        String model = Build.MODEL == null ? "" : Build.MODEL.toLowerCase();
        String product = Build.PRODUCT == null ? "" : Build.PRODUCT.toLowerCase();
        String hardware = Build.HARDWARE == null ? "" : Build.HARDWARE.toLowerCase();
        return fingerprint.startsWith("generic")
                || fingerprint.contains("emulator")
                || model.contains("sdk")
                || model.contains("emulator")
                || product.contains("sdk")
                || product.contains("emulator")
                || product.contains("generic")
                || hardware.contains("goldfish")
                || hardware.contains("ranchu");
    }

    private void applyBacklightBroadcast(String param, int value) {
        Intent intent = new Intent(ACTION_SET_DISPLAY);
        intent.putExtra("extra_param", param);
        intent.putExtra(param, value);
        context.sendBroadcast(intent);
    }

    // ---------------------------------------------------------------- hardware state sync & reverse handling

    private boolean readHeadlightState() {
        try {
            return Settings.System.getInt(context.getContentResolver(), KEY_SYSTEM_LIGHT, 0) != 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public boolean isHeadlightOn() {
        return readHeadlightState();
    }

    private void applyHeadlightAutoDim(boolean headlightsOn) {
        if (released) return;
        Listener l = listener;
        if (l != null) {
            // Blood blends solar twilight, manual night dim and headlights into one effective brightness.
            l.onHeadlightsChanged(headlightsOn);
            return;
        }
        if (screenOff || !isHeadlightAutoDimEnabled()) return;
        boolean night = headlightsOn || isNightDimEnabled();
        float target = night ? getNightBrightness() : getDayBrightness();
        if (Math.abs(lastWindowBrightness - target) < 0.001f) return;
        setBrightness(target);
    }

    private void flushPrefsAndBlackout() {
        try {
            prefs.edit().commit();
        } catch (Throwable ignored) {
        }
        setScreenOff(true);
    }

    private void enforceWakeVolumeCap() {
        if (isMuted()) return;
        float cap = clamp01(getChannelVolume(CHANNEL_WAKE));
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) {
            if (getChannelVolume(CHANNEL_MEDIA) > cap) {
                setChannelVolume(CHANNEL_MEDIA, cap);
                notifyBloodVolume(getMediaVolumePct(), isMuted());
            }
            return;
        }
        try {
            if (am.isStreamMute(AudioManager.STREAM_MUSIC)) return;
        } catch (Throwable ignored) {
            return;
        }
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int current = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        int target = max > 0 ? clamp(Math.round(max * cap), 0, max) : 0;
        if (current <= target) return;
        final AudioManager manager = am;
        final int targetVol = target;
        final float capFraction = cap;
        volumeClampRunnable = new Runnable() {
            private int steps = 0;

            @Override
            public void run() {
                volumeClampRunnable = null;
                if (released) return;
                if (isMuted()) return;
                int cur;
                try {
                    if (manager.isStreamMute(AudioManager.STREAM_MUSIC)) return;
                    cur = manager.getStreamVolume(AudioManager.STREAM_MUSIC);
                } catch (Throwable ignored) {
                    return;
                }
                if (cur <= targetVol) {
                    if (isMuted()) return;
                    setChannelVolume(CHANNEL_MEDIA, capFraction);
                    notifyBloodVolume(getMediaVolumePct(), isMuted());
                    return;
                }
                if (steps >= MAX_CLAMP_STEPS) return;
                try {
                    manager.setStreamVolume(AudioManager.STREAM_MUSIC, cur - 1, 0);
                } catch (Throwable ignored) {
                    return;
                }
                int after;
                try {
                    after = manager.getStreamVolume(AudioManager.STREAM_MUSIC);
                } catch (Throwable ignored) {
                    return;
                }
                if (after >= cur) return;
                steps++;
                if (steps >= MAX_CLAMP_STEPS) return;
                volumeClampRunnable = this;
                mainHandler.postDelayed(this, 35L);
            }
        };
        mainHandler.post(volumeClampRunnable);
    }

    private void cancelVolumeClamp() {
        if (volumeClampRunnable != null) {
            mainHandler.removeCallbacks(volumeClampRunnable);
            volumeClampRunnable = null;
        }
    }

    private void notifyBloodVolume(int pct, boolean muted) {
        notifyBloodVolume(pct, muted, true);
    }

    private void notifyBloodVolume(int pct, boolean muted, boolean rebaseScv) {
        lastSyncedVolumePct = pct;
        lastSyncedMuted = muted;
        Listener l = listener;
        if (l != null) l.onVolumeChanged(pct, muted, rebaseScv);
    }

    private void syncExternalMute(boolean muted) {
        if (released || reverseActive) return;
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am != null) {
            try {
                boolean currentMute = am.isStreamMute(AudioManager.STREAM_MUSIC);
                if (currentMute != muted) {
                    am.adjustStreamVolume(
                            AudioManager.STREAM_MUSIC,
                            muted ? AudioManager.ADJUST_MUTE : AudioManager.ADJUST_UNMUTE,
                            0);
                }
            } catch (Throwable ignored) {
            }
        }
        if (!muted && scvAppliedPct >= 0) {
            scvAppliedPct = -1;
            scvAppliedElapsedMs = -1L;
            setChannelVolume(CHANNEL_MEDIA, getChannelVolume(CHANNEL_MEDIA));
        }
        int pct = scvAppliedPct >= 0 ? getBaseMediaVolumePct() : getMediaVolumePct();
        if (pct == lastSyncedVolumePct && muted == lastSyncedMuted) return;
        notifyBloodVolume(pct, muted, false);
    }

    private void syncExternalVolume() {
        if (released || reverseActive || scvApplying) return;
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        int pct = getMediaVolumePct();
        boolean muted = isMuted();
        if (scvAppliedPct >= 0) {
            if (pct == scvAppliedPct) return;
            long sinceApplied = scvAppliedElapsedMs > 0L
                    ? SystemClock.elapsedRealtime() - scvAppliedElapsedMs
                    : Long.MAX_VALUE;
            if (sinceApplied >= 0L && sinceApplied <= SCV_SYNC_TOLERANCE_MS
                    && Math.abs(pct - scvAppliedPct) <= SCV_SYNC_TOLERANCE_PCT) {
                return;
            }
        }
        scvAppliedPct = -1;
        scvAppliedElapsedMs = -1L;
        float fraction = pct / 100f;
        prefs.edit().putFloat(PREF_VOL_PREFIX + CHANNEL_MEDIA, fraction).apply();
        lastNwdVolume = clamp(Math.round(fraction * NWD_MAX_VOLUME), 0, NWD_MAX_VOLUME);
        if (pct == lastSyncedVolumePct && muted == lastSyncedMuted) return;
        notifyBloodVolume(pct, muted);
    }

    private void applyNwdVolume(int targetNwd) {
        int target = clamp(targetNwd, 0, NWD_MAX_VOLUME);
        if (invokeSettingFeature(
                "setAudioParam",
                new Class<?>[]{int.class, int.class},
                AUDIO_PARA_SYSTEM_VOLUME,
                target)) {
            lastNwdVolume = target;
            return;
        }
        sendNwdVolume((float) target / (float) NWD_MAX_VOLUME);
    }

    private void handleReverseEngage() {
        if (released || reverseActive) return;
        reverseActive = true;
        reverseSavedVolume = -1;
        reverseSavedMuted = false;
        reverseMuteApplied = false;
        reverseLowerApplied = false;
        Listener l = listener;
        if (l != null) l.onReverseStateChanged(true);

        int mode = getReverseAudioMode();
        if (mode == REVERSE_AUDIO_KEEP) return;
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        try {
            reverseSavedVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            reverseSavedMuted = am.isStreamMute(AudioManager.STREAM_MUSIC);
            if (mode == REVERSE_AUDIO_MUTE) {
                if (!reverseSavedMuted) {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0);
                    broadcastSetMute(true);
                    reverseMuteApplied = true;
                }
            } else if (mode == REVERSE_AUDIO_LOWER && !reverseSavedMuted) {
                int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                int half = Math.max(0, reverseSavedVolume / 2);
                am.setStreamVolume(AudioManager.STREAM_MUSIC, half, 0);
                if (max > 0) {
                    applyNwdVolume(Math.round((float) half * NWD_MAX_VOLUME / (float) max));
                }
                reverseLowerApplied = true;
            }
            lastSyncedVolumePct = getMediaVolumePct();
            lastSyncedMuted = isMuted();
        } catch (Throwable t) {
            Log.w(TAG, "Reverse audio enforcement failed: " + t.getMessage());
        }
    }

    private void handleReverseExit() {
        if (released || !reverseActive) return;
        reverseActive = false;
        boolean changedVolume = false;
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am != null && reverseSavedVolume >= 0) {
            try {
                if (reverseMuteApplied) {
                    if (!reverseSavedMuted) {
                        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0);
                        broadcastSetMute(false);
                    }
                    changedVolume = true;
                } else if (reverseLowerApplied) {
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, reverseSavedVolume, 0);
                    int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                    if (max > 0) {
                        applyNwdVolume(Math.round((float) reverseSavedVolume * NWD_MAX_VOLUME / (float) max));
                    }
                    if (am.isStreamMute(AudioManager.STREAM_MUSIC) != reverseSavedMuted) {
                        am.adjustStreamVolume(
                                AudioManager.STREAM_MUSIC,
                                reverseSavedMuted ? AudioManager.ADJUST_MUTE : AudioManager.ADJUST_UNMUTE,
                                0);
                        broadcastSetMute(reverseSavedMuted);
                    }
                    changedVolume = true;
                }
            } catch (Throwable t) {
                Log.w(TAG, "Reverse audio restore failed: " + t.getMessage());
            }
        }
        reverseSavedVolume = -1;
        reverseSavedMuted = false;
        reverseMuteApplied = false;
        reverseLowerApplied = false;
        lastSyncedVolumePct = getMediaVolumePct();
        lastSyncedMuted = isMuted();
        Listener l = listener;
        if (l != null) {
            l.onReverseStateChanged(false);
            if (changedVolume) {
                int reportPct = scvAppliedPct >= 0 ? getBaseMediaVolumePct() : lastSyncedVolumePct;
                l.onVolumeChanged(reportPct, lastSyncedMuted, false);
            }
        }
    }

    // ---------------------------------------------------------------- car & reverse camera

    /** Persists whether CarPlay auto-launches when Bluetooth connects. */
    public void setAutoLaunchCarPlay(boolean enabled) {
        prefs.edit().putBoolean(PREF_AUTO_LAUNCH_CARPLAY, enabled).apply();
    }

    public boolean isAutoLaunchCarPlayEnabled() {
        return prefs.getBoolean(PREF_AUTO_LAUNCH_CARPLAY, true);
    }

    /** Persists whether Bluetooth automatically reconnects to paired devices. */
    public void setAutoReconnect(boolean enabled) {
        prefs.edit().putBoolean(PREF_AUTO_RECONNECT, enabled).apply();
    }

    public boolean isAutoReconnectEnabled() {
        return prefs.getBoolean(PREF_AUTO_RECONNECT, true);
    }

    /** Overrides handbrake video lock (SYSTEM_HAND_BREAK). */
    public void setAllowDrivingVideo(boolean allow) {
        prefs.edit().putBoolean(PREF_ALLOW_DRIVING_VIDEO, allow).apply();
        putSystemInt("SYSTEM_HAND_BREAK", allow ? 1 : 0);
    }

    public boolean isAllowDrivingVideo() {
        return prefs.getBoolean(PREF_ALLOW_DRIVING_VIDEO, false);
    }

    /** Enables or disables stock touch key tone (SYSTEM_KEY_TONE). */
    public void setTouchKeyBeep(boolean enabled) {
        prefs.edit().putBoolean(PREF_TOUCH_KEY_BEEP, enabled).apply();
        putSystemInt("SYSTEM_KEY_TONE", enabled ? 1 : 0);
    }

    public boolean isTouchKeyBeepEnabled() {
        return prefs.getBoolean(PREF_TOUCH_KEY_BEEP, false);
    }

    /** Persists 24-hour clock preference. */
    public void setClock24h(boolean enabled) {
        prefs.edit().putBoolean(PREF_CLOCK_24H, enabled).apply();
    }

    public boolean isClock24hEnabled() {
        return prefs.getBoolean(PREF_CLOCK_24H, true);
    }

    /** Persists metric (false) vs imperial (true) speed/distance units. */
    public void setImperialUnits(boolean imperial) {
        prefs.edit().putBoolean(PREF_UNIT_IMPERIAL, imperial).apply();
    }

    public boolean isImperialUnitsEnabled() {
        return prefs.getBoolean(PREF_UNIT_IMPERIAL, false);
    }

    /** Persists Celsius (false) vs Fahrenheit (true) temperature units. */
    public void setTemperatureFahrenheit(boolean fahrenheit) {
        prefs.edit().putBoolean(PREF_TEMP_FAHRENHEIT, fahrenheit).apply();
    }

    public boolean isTemperatureFahrenheitEnabled() {
        return prefs.getBoolean(PREF_TEMP_FAHRENHEIT, false);
    }

    /** Persists automatic network/GPS time mode. */
    public void setAutoTime(boolean enabled) {
        prefs.edit().putBoolean(PREF_AUTO_TIME, enabled).apply();
        manualTimeSet = !enabled;
    }

    public boolean isAutoTimeEnabled() {
        return prefs.getBoolean(PREF_AUTO_TIME, true);
    }

    /** Persists automatic network timezone mode. */
    public void setAutoTimezone(boolean enabled) {
        prefs.edit().putBoolean(PREF_AUTO_TIMEZONE, enabled).apply();
        if (enabled) {
            prefs.edit().remove(PREF_TIMEZONE_OVERRIDE).apply();
            try {
                TimeZone.setDefault(null);
            } catch (Throwable ignored) {
            }
        }
    }

    public String getTimezoneOverride() {
        return prefs.getString(PREF_TIMEZONE_OVERRIDE, "");
    }

    public void setTimezoneOverride(String tzId) {
        if (tzId == null || tzId.length() == 0 || !isValidTimeZoneId(tzId)) {
            prefs.edit().remove(PREF_TIMEZONE_OVERRIDE).apply();
        } else {
            prefs.edit().putString(PREF_TIMEZONE_OVERRIDE, tzId).apply();
        }
    }

    public boolean isAutoTimezoneEnabled() {
        return prefs.getBoolean(PREF_AUTO_TIMEZONE, true);
    }

    /** Persists offline GPS-to-RTC clock sync preference. */
    public void setGpsRtcSync(boolean enabled) {
        prefs.edit().putBoolean(PREF_GPS_RTC_SYNC, enabled).apply();
    }

    public boolean isGpsRtcSyncEnabled() {
        return prefs.getBoolean(PREF_GPS_RTC_SYNC, true);
    }

    /** Enables or disables ACC quick-wake (persist.nwd.autowakeup). */
    public void setQuickWake(boolean enabled) {
        prefs.edit().putBoolean(PREF_QUICK_WAKE, enabled).apply();
        setSystemProperty("persist.nwd.autowakeup", enabled ? "1" : "0");
    }

    public boolean isQuickWakeEnabled() {
        return prefs.getBoolean(PREF_QUICK_WAKE, true);
    }

    /** Sets reverse gear audio behavior: 0=Mute, 1=Lower, 2=Keep. */
    public void setReverseAudioMode(int mode) {
        int clamped = clamp(mode, REVERSE_AUDIO_MUTE, REVERSE_AUDIO_KEEP);
        prefs.edit().putInt(PREF_REVERSE_AUDIO_MODE, clamped).apply();
    }

    public int getReverseAudioMode() {
        return prefs.getInt(PREF_REVERSE_AUDIO_MODE, REVERSE_AUDIO_LOWER);
    }

    /** Sets reverse camera horizontal mirror preference. */
    public void setReverseMirror(boolean mirror) {
        prefs.edit().putBoolean(PREF_REVERSE_MIRROR, mirror).apply();
    }

    public boolean isReverseMirrorEnabled() {
        return prefs.getBoolean(PREF_REVERSE_MIRROR, true);
    }

    /** Sets whether reverse gear automatically switches to camera view. */
    public void setReverseAutoSwitch(boolean enabled) {
        prefs.edit().putBoolean(PREF_REVERSE_AUTO_SWITCH, enabled).apply();
    }

    public boolean isReverseAutoSwitchEnabled() {
        return prefs.getBoolean(PREF_REVERSE_AUTO_SWITCH, true);
    }

    /** Persists floating Volume HUD placement: 0=Top, 1=Left, 2=Right. */
    public void setVolumeHudPos(int pos) {
        int clamped = clamp(pos, VOLUME_HUD_TOP, VOLUME_HUD_RIGHT);
        prefs.edit().putInt(PREF_VOLUME_HUD_POS, clamped).apply();
    }

    public int getVolumeHudPos() {
        return clamp(prefs.getInt(PREF_VOLUME_HUD_POS, VOLUME_HUD_TOP), VOLUME_HUD_TOP, VOLUME_HUD_RIGHT);
    }

    /** Persists speed-compensated volume level: 0=Off, 1=Low, 2=Med, 3=High. */
    public void setScvLevel(int level) {
        prefs.edit().putInt(PREF_SCV_LEVEL, clamp(level, 0, 3)).apply();
    }

    public int getScvLevel() {
        return clamp(prefs.getInt(PREF_SCV_LEVEL, 0), 0, 3);
    }

    /** Persists smart Bluetooth auto-resume on ACC wake. */
    public void setBtAutoResume(boolean enabled) {
        prefs.edit().putBoolean(PREF_BT_AUTO_RESUME, enabled).apply();
    }

    public boolean isBtAutoResumeEnabled() {
        return prefs.getBoolean(PREF_BT_AUTO_RESUME, true);
    }

    /** Persists SpeedTrip speed alert limit from option index 0..4 -> 0/60/80/100/120 km/h. */
    public void setSpeedAlertIndex(int index) {
        int i = clamp(index, 0, SPEED_ALERT_CHOICES_KMH.length - 1);
        prefs.edit().putInt(PREF_SPEED_ALERT_KMH, SPEED_ALERT_CHOICES_KMH[i]).apply();
    }

    public void setSpeedAlertKmh(int kmh) {
        int best = 0;
        int bestDist = Integer.MAX_VALUE;
        for (int choice : SPEED_ALERT_CHOICES_KMH) {
            int dist = Math.abs(choice - kmh);
            if (dist < bestDist) {
                bestDist = dist;
                best = choice;
            }
        }
        prefs.edit().putInt(PREF_SPEED_ALERT_KMH, best).apply();
    }

    public int getSpeedAlertKmh() {
        return prefs.getInt(PREF_SPEED_ALERT_KMH, 0);
    }

    public void setMotionLockEnabled(boolean enabled) {
        prefs.edit().putBoolean(PREF_MOTION_LOCK, enabled).apply();
    }

    public boolean isMotionLockEnabled() {
        return prefs.getBoolean(PREF_MOTION_LOCK, true);
    }

    public void setReturnPillEnabled(boolean enabled) {
        prefs.edit().putBoolean(PREF_RETURN_PILL, enabled).apply();
    }

    public boolean isReturnPillEnabled() {
        return prefs.getBoolean(PREF_RETURN_PILL, false);
    }

    /** Persists boot-time Auto-ZRAM & OOM protection toggle (Blood slot 42). */
    public void setAutoZramEnabled(boolean enabled) {
        prefs.edit().putBoolean(PREF_AUTO_ZRAM, enabled).apply();
    }

    public boolean isAutoZramEnabled() {
        return prefs.getBoolean(PREF_AUTO_ZRAM, false);
    }

    /** Compact serialized Dock/Quick Shade shortcut slots synced to Blood string slot 28. */
    public String getShortcutsSerialized() {
        String raw = prefs.getString(PREF_SHORTCUTS, DEFAULT_SHORTCUTS);
        return normalizeShortcuts(raw);
    }

    public void setShortcutsSerialized(String raw) {
        prefs.edit().putString(PREF_SHORTCUTS, normalizeShortcuts(raw)).apply();
    }

    /** Compact serialized steering-wheel/panel key bindings synced to Blood string slot 37. */
    public String getKeymapSerialized() {
        String raw = prefs.getString(PREF_KEYMAP, DEFAULT_KEYMAP);
        return normalizeKeymap(raw);
    }

    public void setKeymapSerialized(String raw) {
        prefs.edit().putString(PREF_KEYMAP, normalizeKeymap(raw)).apply();
    }

    private static String normalizeKeymap(String raw) {
        String[] defaults = DEFAULT_KEYMAP.split(",");
        int[] slots = new int[9];
        for (int i = 0; i < slots.length && i < defaults.length; i++) {
            try {
                slots[i] = clamp(Integer.parseInt(defaults[i].trim()), 0, 11);
            } catch (Exception e) {
                slots[i] = 0;
            }
        }
        if (raw != null && raw.length() > 0) {
            String[] tokens = raw.split(",", -1);
            for (int i = 0; i < slots.length && i < tokens.length; i++) {
                try {
                    slots[i] = clamp(Integer.parseInt(tokens[i].trim()), 0, 11);
                } catch (Exception ignored) {
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < slots.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(slots[i]);
        }
        return sb.toString();
    }

    /** Persists active audio source label index (0 Bluetooth, 1 Android, 2 CarPlay, 3 Radio, 4 USB/AUX). */
    public int getAudioSource() {
        return clamp(prefs.getInt(PREF_AUDIO_SOURCE, 0), 0, AUDIO_SOURCE_COUNT - 1);
    }

    public void setAudioSource(int idx) {
        int src = clamp(idx, 0, AUDIO_SOURCE_COUNT - 1);
        prefs.edit().putInt(PREF_AUDIO_SOURCE, src).apply();
        Intent intent = new Intent(ACTION_CHANGE_SOURCE);
        intent.putExtra("extra_source_id", (byte) src);
        context.sendBroadcast(intent);
    }

    public boolean isCameraPeekActive() {
        return cameraPeekActive;
    }

    /** Temporarily previews the rear camera via ZLink reverse-camera actions when available. */
    public void toggleCameraPeek() {
        boolean next = !cameraPeekActive;
        boolean hasZlink = isPackageInstalled("com.zjinnova.zlink");
        boolean hasBackcar = isPackageInstalled("com.nwd.backcar") || isPackageInstalled("com.nwd.kernel");
        if (!hasZlink && !hasBackcar) {
            cameraPeekActive = false;
            notifyStatus("No reverse camera service available");
            return;
        }
        Intent intent = new Intent(next ? ACTION_BACKCAR_START : ACTION_BACKCAR_STOP);
        if (hasZlink) {
            intent.setPackage("com.zjinnova.zlink");
        }
        context.sendBroadcast(intent);
        cameraPeekActive = next;
        notifyStatus(next ? "Camera peek on" : "Camera peek off");
    }

    private static String normalizeShortcuts(String raw) {
        int[] dock = {0, 1, 2, 3, 4};
        int[] shade = {0, 1, 2, 3};
        if (raw == null) raw = "";
        int bar = raw.indexOf('|');
        String left = bar >= 0 ? raw.substring(0, bar) : raw;
        String right = bar >= 0 ? raw.substring(bar + 1) : "";
        parseSlotList(left, dock, 10);
        parseSlotList(right, shade, 8);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < dock.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(dock[i]);
        }
        sb.append('|');
        for (int i = 0; i < shade.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(shade[i]);
        }
        return sb.toString();
    }

    private static void parseSlotList(String part, int[] out, int maxExclusive) {
        if (part == null || part.length() == 0) return;
        String[] tokens = part.split(",");
        for (int i = 0; i < out.length && i < tokens.length; i++) {
            try {
                int v = Integer.parseInt(tokens[i].trim());
                out[i] = clamp(v, 0, maxExclusive - 1);
            } catch (Exception ignored) {
            }
        }
    }

    public void setCallActive(boolean active) {
        this.callActive = active;
    }

    /** Gentle, non-blocking over-speed chime; suppressed when muted, in call, or in reverse. */
    public void playSpeedAlertBeep() {
        if (released || screenOff || reverseActive || callActive || isMuted()) return;
        try {
            if (speedAlertTone == null) {
                speedAlertTone = new ToneGenerator(AudioManager.STREAM_NOTIFICATION, 55);
            }
            speedAlertTone.startTone(ToneGenerator.TONE_PROP_BEEP, 180);
            mainHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (speedAlertTone != null) {
                        try {
                            speedAlertTone.stopTone();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }, 220L);
        } catch (Throwable t) {
            Log.w(TAG, "Unable to play speed alert beep: " + t.getMessage());
        }
    }

    public void setAccContext(GpsMonitor gps, BluetoothBridge bt) {
        this.gpsMonitor = gps;
        this.bluetoothBridge = bt;
    }

    public void handleColdBootAcc() {
        handleAccOn(true);
    }

    private void handleAccOff() {
        if (healthBridge != null) {
            healthBridge.disableAdbWifiOnAccOff();
        }
        long nowMs = System.currentTimeMillis();
        int latE5 = gpsMonitor != null ? gpsMonitor.getLatE5() : 0;
        int lonE5 = gpsMonitor != null ? gpsMonitor.getLonE5() : 0;
        float tripKm = gpsMonitor != null ? gpsMonitor.getTripKm() : prefs.getFloat(PREF_ACTIVE_TRIP_KM, 0f);
        int tripMin = gpsMonitor != null ? gpsMonitor.getTripMinutes() : prefs.getInt(PREF_ACTIVE_TRIP_MIN, 0);
        int tripAvg = gpsMonitor != null ? gpsMonitor.getAvgSpeedKmh() : prefs.getInt(PREF_ACTIVE_TRIP_AVG, 0);
        int tripMax = gpsMonitor != null ? gpsMonitor.getMaxSpeedKmh() : prefs.getInt(PREF_ACTIVE_TRIP_MAX, 0);
        long tripStartSec = gpsMonitor != null ? gpsMonitor.getTripStartEpochSec()
                : prefs.getLong(PREF_ACTIVE_TRIP_START_EPOCH_SEC, 0L);
        long tripElapsedMs = gpsMonitor != null ? gpsMonitor.getTripElapsedMs() : 0L;
        boolean wasPlaying = bluetoothBridge != null && bluetoothBridge.isPlaying();

        SharedPreferences.Editor ed = prefs.edit()
                .putLong(PREF_ACC_OFF_EPOCH_MS, nowMs)
                .putBoolean(PREF_ACC_OFF_WAS_PLAYING, wasPlaying)
                .putFloat(PREF_ACTIVE_TRIP_KM, tripKm)
                .putInt(PREF_ACTIVE_TRIP_MIN, tripMin)
                .putInt(PREF_ACTIVE_TRIP_AVG, tripAvg)
                .putInt(PREF_ACTIVE_TRIP_MAX, tripMax)
                .putLong(PREF_ACTIVE_TRIP_ELAPSED_MS, Math.max(0L, tripElapsedMs))
                .putLong(PREF_ACTIVE_TRIP_START_EPOCH_SEC, tripStartSec);
        if (latE5 != 0 || lonE5 != 0) {
            ed.putBoolean(PREF_PARKED_VALID, true)
                    .putInt(PREF_PARKED_LAT_E5, latE5)
                    .putInt(PREF_PARKED_LON_E5, lonE5)
                    .putLong(PREF_PARKED_EPOCH_SEC, nowMs / 1000L)
                    .putString(PREF_PARKED_TIME_LABEL, formatAccClock(nowMs));
        }
        try {
            ed.commit();
        } catch (Throwable ignored) {
            ed.apply();
        }
        notifyTripDataChanged();
        Listener l = listener;
        if (l != null) l.onAccOff();
    }

    private void handleAccOn(boolean coldBoot) {
        long offMs = prefs.getLong(PREF_ACC_OFF_EPOCH_MS, 0L);
        if (offMs <= 0L) return;
        long nowMs = System.currentTimeMillis();
        long elapsedMs = Math.max(0L, nowMs - offMs);
        boolean wasPlaying = prefs.getBoolean(PREF_ACC_OFF_WAS_PLAYING, false);
        SharedPreferences.Editor ed = prefs.edit()
                .remove(PREF_ACC_OFF_EPOCH_MS)
                .remove(PREF_ACC_OFF_WAS_PLAYING);
        boolean dataChanged = false;
        if (elapsedMs < ACC_TRIP_CONTINUITY_MS) {
            if (coldBoot && gpsMonitor != null) {
                float km = prefs.getFloat(PREF_ACTIVE_TRIP_KM, 0f);
                int max = prefs.getInt(PREF_ACTIVE_TRIP_MAX, 0);
                long savedElapsedMs = prefs.getLong(PREF_ACTIVE_TRIP_ELAPSED_MS, -1L);
                if (savedElapsedMs < 0L) {
                    int mins = prefs.getInt(PREF_ACTIVE_TRIP_MIN, 0);
                    savedElapsedMs = Math.max(0, mins) * 60000L;
                }
                gpsMonitor.restoreTripState(km, savedElapsedMs, max);
                dataChanged = true;
            }
        } else {
            float km = prefs.getFloat(PREF_ACTIVE_TRIP_KM, 0f);
            int mins = prefs.getInt(PREF_ACTIVE_TRIP_MIN, 0);
            int avg = prefs.getInt(PREF_ACTIVE_TRIP_AVG, 0);
            int max = prefs.getInt(PREF_ACTIVE_TRIP_MAX, 0);
            if (km >= TRIP_ARCHIVE_MIN_KM || mins >= TRIP_ARCHIVE_MIN_MINUTES) {
                appendTripRecord(km, mins, avg, max, offMs);
                dataChanged = true;
            }
            ed.remove(PREF_ACTIVE_TRIP_KM)
                    .remove(PREF_ACTIVE_TRIP_MIN)
                    .remove(PREF_ACTIVE_TRIP_AVG)
                    .remove(PREF_ACTIVE_TRIP_MAX)
                    .remove(PREF_ACTIVE_TRIP_START_EPOCH_SEC)
                    .remove(PREF_ACTIVE_TRIP_ELAPSED_MS);
            if (gpsMonitor != null) gpsMonitor.resetTrip();
        }
        try {
            ed.commit();
        } catch (Throwable ignored) {
            ed.apply();
        }
        notifyTripDataChanged();
        boolean resume = wasPlaying && isBtAutoResumeEnabled();
        Listener l = listener;
        if (l != null) l.onAccOn(resume);
    }

    public void clearSavedActiveTrip() {
        prefs.edit()
                .remove(PREF_ACTIVE_TRIP_KM)
                .remove(PREF_ACTIVE_TRIP_MIN)
                .remove(PREF_ACTIVE_TRIP_AVG)
                .remove(PREF_ACTIVE_TRIP_MAX)
                .remove(PREF_ACTIVE_TRIP_START_EPOCH_SEC)
                .remove(PREF_ACTIVE_TRIP_ELAPSED_MS)
                .apply();
    }

    public void archiveCurrentTripAndReset(GpsMonitor gps) {
        if (gps == null) return;
        float km = gps.getTripKm();
        int mins = gps.getTripMinutes();
        int avg = gps.getAvgSpeedKmh();
        int max = gps.getMaxSpeedKmh();
        boolean archived = false;
        if (km > 0f || mins > 0 || max > 0) {
            appendTripRecord(km, mins, avg, max, System.currentTimeMillis());
            archived = true;
        }
        clearSavedActiveTrip();
        gps.resetTrip();
        notifyTripDataChanged();
        Listener l = listener;
        if (l != null) l.onStatusMessage(archived ? "Trip archived" : "No active trip to archive");
    }

    private void appendTripRecord(float km, int mins, int avg, int max, long nowMs) {
        int id = prefs.getInt(PREF_TRIP_NEXT_ID, 1);
        int tenths = Math.max(0, Math.round(km * 10f));
        String label = formatTripDate(nowMs);
        String line = id + "\t" + label + "\t" + tenths + "\t" + Math.max(0, mins)
                + "\t" + Math.max(0, avg) + "\t" + Math.max(0, max);
        String existing = prefs.getString(PREF_TRIP_HISTORY, "");
        String combined = existing == null || existing.length() == 0 ? line : line + "\n" + existing;
        String capped = capTripHistory(combined, TRIP_HISTORY_MAX);
        prefs.edit()
                .putString(PREF_TRIP_HISTORY, capped)
                .putInt(PREF_TRIP_NEXT_ID, id + 1)
                .apply();
    }

    private static String capTripHistory(String history, int maxLines) {
        if (history == null || history.length() == 0) return "";
        String[] raw = history.split("\n");
        StringBuilder sb = new StringBuilder();
        int kept = 0;
        for (String part : raw) {
            if (part == null || part.trim().length() == 0) continue;
            if (kept >= maxLines) break;
            if (sb.length() > 0) sb.append('\n');
            sb.append(part);
            kept++;
        }
        return sb.toString();
    }

    public String getTripHistorySerialized() {
        String h = prefs.getString(PREF_TRIP_HISTORY, "");
        return h == null ? "" : h;
    }

    public void deleteTripAtIndex(int idx) {
        String history = getTripHistorySerialized();
        if (history.length() == 0 || idx < 0) return;
        String[] raw = history.split("\n");
        StringBuilder sb = new StringBuilder();
        int seen = 0;
        for (String part : raw) {
            if (part == null || part.length() == 0) continue;
            if (seen == idx) {
                seen++;
                continue;
            }
            if (sb.length() > 0) sb.append('\n');
            sb.append(part);
            seen++;
        }
        prefs.edit().putString(PREF_TRIP_HISTORY, sb.toString()).apply();
        notifyTripDataChanged();
    }

    public void clearTripHistory() {
        prefs.edit().remove(PREF_TRIP_HISTORY).apply();
        notifyTripDataChanged();
    }

    public String getParkedEncoded() {
        if (!prefs.getBoolean(PREF_PARKED_VALID, false)) return "";
        int lat = prefs.getInt(PREF_PARKED_LAT_E5, 0);
        int lon = prefs.getInt(PREF_PARKED_LON_E5, 0);
        if (lat == 0 && lon == 0) return "";
        long epoch = prefs.getLong(PREF_PARKED_EPOCH_SEC, 0L);
        String label = prefs.getString(PREF_PARKED_TIME_LABEL, "");
        if (label == null) label = "";
        return lat + "\t" + lon + "\t" + epoch + "\t" + label;
    }

    public void markParkedNow(GpsMonitor gps) {
        int lat = gps != null ? gps.getLatE5() : 0;
        int lon = gps != null ? gps.getLonE5() : 0;
        if (lat == 0 && lon == 0) {
            Listener l = listener;
            if (l != null) l.onStatusMessage("No GPS fix to save parked spot");
            return;
        }
        long nowMs = System.currentTimeMillis();
        prefs.edit()
                .putBoolean(PREF_PARKED_VALID, true)
                .putInt(PREF_PARKED_LAT_E5, lat)
                .putInt(PREF_PARKED_LON_E5, lon)
                .putLong(PREF_PARKED_EPOCH_SEC, nowMs / 1000L)
                .putString(PREF_PARKED_TIME_LABEL, formatAccClock(nowMs))
                .apply();
        notifyTripDataChanged();
        Listener l = listener;
        if (l != null) l.onStatusMessage("Parked spot saved");
    }

    public void clearParked() {
        prefs.edit()
                .remove(PREF_PARKED_VALID)
                .remove(PREF_PARKED_LAT_E5)
                .remove(PREF_PARKED_LON_E5)
                .remove(PREF_PARKED_EPOCH_SEC)
                .remove(PREF_PARKED_TIME_LABEL)
                .apply();
        notifyTripDataChanged();
    }

    private void notifyTripDataChanged() {
        Listener l = listener;
        if (l != null) l.onTripDataChanged();
    }

    private String formatAccClock(long nowMs) {
        SimpleDateFormat fmt = new SimpleDateFormat(isClock24hEnabled() ? "HH:mm" : "h:mm a", Locale.US);
        fmt.setTimeZone(getDisplayTimeZone());
        return fmt.format(new Date(nowMs));
    }

    private String formatTripDate(long nowMs) {
        SimpleDateFormat fmt = new SimpleDateFormat("MMM d, HH:mm", Locale.US);
        fmt.setTimeZone(getDisplayTimeZone());
        return fmt.format(new Date(nowMs));
    }

    /** Returns all 42 persisted settings in Blood `apply_persisted_settings` slot order. */
    public int[] snapshotSettings() {
        return new int[]{
                getEqPreset(),
                isLoudnessEnabled() ? 1 : 0,
                getEqBand(0),
                getEqBand(1),
                getEqBand(2),
                getBalance(),
                getFader(),
                Math.round(getChannelVolume(CHANNEL_MEDIA) * 100f),
                Math.round(getChannelVolume(CHANNEL_NAV) * 100f),
                Math.round(getChannelVolume(CHANNEL_BT) * 100f),
                Math.round(getChannelVolume(CHANNEL_WAKE) * 100f),
                Math.round(getDayBrightness() * 100f),
                Math.round(getNightBrightness() * 100f),
                isHeadlightAutoDimEnabled() ? 1 : 0,
                getPicturePreset(),
                getContrastPct(),
                getSaturationPct(),
                isAutoLaunchCarPlayEnabled() ? 1 : 0,
                isAllowDrivingVideo() ? 1 : 0,
                getReverseAudioMode(),
                isReverseAutoSwitchEnabled() ? 1 : 0,
                isReverseMirrorEnabled() ? 1 : 0,
                isQuickWakeEnabled() ? 1 : 0,
                isTouchKeyBeepEnabled() ? 1 : 0,
                isAutoReconnectEnabled() ? 1 : 0,
                isNightDimEnabled() ? 1 : 0,
                getVolumeHudPos(),
                isClock24hEnabled() ? 1 : 0,
                isImperialUnitsEnabled() ? 1 : 0,
                isTemperatureFahrenheitEnabled() ? 1 : 0,
                isAutoTimeEnabled() ? 1 : 0,
                isAutoTimezoneEnabled() ? 1 : 0,
                isGpsRtcSyncEnabled() ? 1 : 0,
                getAutoNightMode(),
                getNightTintMode(),
                isNightTintAutoEnabled() ? 1 : 0,
                getScvLevel(),
                isBtAutoResumeEnabled() ? 1 : 0,
                getSpeedAlertKmh(),
                isMotionLockEnabled() ? 1 : 0,
                isReturnPillEnabled() ? 1 : 0,
                isAutoZramEnabled() ? 1 : 0
        };
    }

    /** Applies a strictly validated settings backup on the main thread and re-enforces hardware. */
    public void applyRestoredSettings(int[] vals, String shortcuts, String timezoneOverride) {
        if (vals == null || vals.length < 42) return;
        setEqPreset(vals[0]);
        setLoudness(vals[1] != 0);
        setEqBand(0, vals[2]);
        setEqBand(1, vals[3]);
        setEqBand(2, vals[4]);
        setSoundStage(vals[5], vals[6]);
        setChannelVolume(CHANNEL_MEDIA, vals[7] / 100f);
        setChannelVolume(CHANNEL_NAV, vals[8] / 100f);
        setChannelVolume(CHANNEL_BT, vals[9] / 100f);
        setChannelVolume(CHANNEL_WAKE, vals[10] / 100f);
        setDayBrightness(vals[11] / 100f);
        setNightBrightness(vals[12] / 100f);
        setHeadlightAutoDim(vals[13] != 0);
        setPicturePreset(vals[14]);
        setPictureParams(vals[15], vals[16]);
        setAutoLaunchCarPlay(vals[17] != 0);
        setAllowDrivingVideo(vals[18] != 0);
        setReverseAudioMode(vals[19]);
        setReverseAutoSwitch(vals[20] != 0);
        setReverseMirror(vals[21] != 0);
        setQuickWake(vals[22] != 0);
        setTouchKeyBeep(vals[23] != 0);
        setAutoReconnect(vals[24] != 0);
        setNightDim(vals[25] != 0);
        setVolumeHudPos(vals[26]);
        setClock24h(vals[27] != 0);
        setImperialUnits(vals[28] != 0);
        setTemperatureFahrenheit(vals[29] != 0);
        setAutoTime(vals[30] != 0);
        setAutoTimezone(vals[31] != 0);
        setGpsRtcSync(vals[32] != 0);
        setAutoNightMode(vals[33]);
        setNightTintMode(vals[34]);
        setNightTintAuto(vals[35] != 0);
        setScvLevel(vals[36]);
        setBtAutoResume(vals[37] != 0);
        setSpeedAlertKmh(vals[38]);
        setMotionLockEnabled(vals[39] != 0);
        setReturnPillEnabled(vals[40] != 0);
        setAutoZramEnabled(vals[41] != 0);
        if (shortcuts != null) setShortcutsSerialized(shortcuts);
        setTimezoneOverride(timezoneOverride);
        applyPersistedSettings();
    }

    /** Enforces persisted display, volume, driving and system settings on startup. */
    public void applyPersistedSettings() {
        final float activeBrightness = isNightDimEnabled() ? getNightBrightness() : getDayBrightness();
        Runnable uiApply = new Runnable() {
            @Override
            public void run() {
                if (released) return;
                try {
                    setBrightness(activeBrightness);
                } catch (Throwable t) {
                    Log.w(TAG, "Unable to apply startup brightness: " + t.getMessage());
                }
                try {
                    setHeadlightAutoDim(isHeadlightAutoDimEnabled());
                } catch (Throwable t) {
                    Log.w(TAG, "Unable to apply headlight auto-dim: " + t.getMessage());
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            uiApply.run();
        } else {
            mainHandler.post(uiApply);
        }

        try {
            int dayVal = clamp(Math.round(getDayBrightness() * 100f), 0, 100);
            int nightVal = clamp(Math.round(getNightBrightness() * 100f), 0, 100);
            putSystemInt("mcu_back_light_day", dayVal);
            invokeSettingFeature("setDayBackLight", new Class<?>[]{int.class}, dayVal);
            putSystemInt("mcu_back_light_night", nightVal);
            setPictureParams(getContrastPct(), getSaturationPct());

            for (int ch = CHANNEL_MEDIA; ch <= CHANNEL_WAKE; ch++) {
                setChannelVolume(ch, getChannelVolume(ch));
            }

            setAllowDrivingVideo(isAllowDrivingVideo());
            setTouchKeyBeep(isTouchKeyBeepEnabled());
            setQuickWake(isQuickWakeEnabled());
            setReverseAudioMode(getReverseAudioMode());
            setReverseAutoSwitch(isReverseAutoSwitchEnabled());
            setReverseMirror(isReverseMirrorEnabled());
            applyFallbackAudioEffects();

            manualTimeSet = !isAutoTimeEnabled();
            if (!isAutoTimezoneEnabled()) {
                String overrideId = prefs.getString(PREF_TIMEZONE_OVERRIDE, "");
                if (isValidTimeZoneId(overrideId)) {
                    TimeZone.setDefault(TimeZone.getTimeZone(overrideId));
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Unable to apply persisted settings: " + t.getMessage());
        }
    }

    // ---------------------------------------------------------------- clock, timezone & offline GPS sync

    public static final class ClockResult {
        public final boolean ok;
        public final String message;

        ClockResult(boolean ok, String message) {
            this.ok = ok;
            this.message = message;
        }
    }

    private static boolean isValidTimeZoneId(String tzId) {
        if (tzId == null || tzId.length() == 0) return false;
        if (!tzId.matches(TIMEZONE_ID_PATTERN)) return false;
        TimeZone tz = TimeZone.getTimeZone(tzId);
        return tz != null && tzId.equals(tz.getID());
    }

    private static int daysInMonth(int year, int month) {
        switch (month) {
            case 2:
                boolean leap = (year % 4 == 0) && ((year % 100 != 0) || (year % 400 == 0));
                return leap ? 29 : 28;
            case 4:
            case 6:
            case 9:
            case 11:
                return 30;
            default:
                return 31;
        }
    }

    public String getDisplayTimeZoneId() {
        if (!isAutoTimezoneEnabled()) {
            String overrideId = prefs.getString(PREF_TIMEZONE_OVERRIDE, "");
            if (isValidTimeZoneId(overrideId)) return overrideId;
        }
        return TimeZone.getDefault().getID();
    }

    public TimeZone getDisplayTimeZone() {
        return TimeZone.getTimeZone(getDisplayTimeZoneId());
    }

    public String getClockSyncLabel() {
        if (gpsSyncSucceeded) return "Synced via GPS";
        if (!isAutoTimeEnabled() || manualTimeSet) return "Manual";
        return "Network";
    }

    public void onSystemTimezoneChanged() {
        if (isAutoTimezoneEnabled()) {
            String overrideId = prefs.getString(PREF_TIMEZONE_OVERRIDE, "");
            if (overrideId != null && overrideId.length() > 0) {
                prefs.edit().remove(PREF_TIMEZONE_OVERRIDE).apply();
            }
        }
    }

    private void notifyClockStateChanged() {
        if (released) return;
        Listener l = listener;
        if (l != null) l.onClockStateChanged();
    }

    /** Applies a validated IANA timezone off the UI thread, posting result and refresh back to main. */
    public void setTimezoneId(final String rawTzId) {
        final String tzId = rawTzId == null ? "" : rawTzId.trim();
        if (!isValidTimeZoneId(tzId)) {
            postClockResult(new ClockResult(false, "Invalid timezone"));
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                final ClockResult result = applyTimezoneIdBlocking(tzId);
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (released) return;
                        if (result.message != null && result.message.length() > 0) {
                            notifyStatus(result.message);
                        }
                        notifyClockStateChanged();
                    }
                });
            }
        }, "set-timezone").start();
    }

    private ClockResult applyTimezoneIdBlocking(String tzId) {
        TimeZone tz = TimeZone.getTimeZone(tzId);
        boolean applied = false;
        try {
            AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (am != null) {
                am.setTimeZone(tzId);
                applied = true;
            }
        } catch (SecurityException e) {
            Log.w(TAG, "SET_TIME_ZONE denied: " + e.getMessage());
        } catch (Throwable t) {
            Log.w(TAG, "Unable to set system timezone: " + t.getMessage());
        }
        if (!applied && tzId.matches(TIMEZONE_ID_PATTERN)) {
            if (runSuCommand("setprop persist.sys.timezone " + tzId)) {
                applied = true;
            }
        }
        try {
            TimeZone.setDefault(tz);
        } catch (Throwable ignored) {
        }
        if (applied) {
            prefs.edit().remove(PREF_TIMEZONE_OVERRIDE).apply();
            return new ClockResult(true, "");
        }
        // Keep an honest app-local display fallback when the OS refuses the change.
        prefs.edit().putString(PREF_TIMEZONE_OVERRIDE, tzId).apply();
        return new ClockResult(false, "Timezone requires system permission");
    }

    private void postClockResult(final ClockResult result) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (released) return;
                if (result.message != null && result.message.length() > 0) {
                    notifyStatus(result.message);
                }
                notifyClockStateChanged();
            }
        });
    }

    private static boolean clockNear(long targetMillis) {
        return Math.abs(System.currentTimeMillis() - targetMillis) < 10000L;
    }

    private boolean runRootSetTime(long targetMillis) {
        Calendar utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.US);
        utc.setTimeInMillis(targetMillis);
        int year = utc.get(Calendar.YEAR);
        int month = utc.get(Calendar.MONTH) + 1;
        int day = utc.get(Calendar.DAY_OF_MONTH);
        int hour = utc.get(Calendar.HOUR_OF_DAY);
        int minute = utc.get(Calendar.MINUTE);
        int second = utc.get(Calendar.SECOND);
        // Android 7.1 toybox date syntax: MMDDhhmmCCYY.ss
        String toyboxArgs = String.format(Locale.US, "%02d%02d%02d%02d%04d.%02d",
                month, day, hour, minute, year, second);
        if (runSuCommand("date -u " + toyboxArgs) && clockNear(targetMillis)) {
            return true;
        }
        // Legacy toolbox fallback: YYYYMMDD.HHmmss
        String toolboxArgs = String.format(Locale.US, "%04d%02d%02d.%02d%02d%02d",
                year, month, day, hour, minute, second);
        return runSuCommand("TZ=UTC date -s " + toolboxArgs) && clockNear(targetMillis);
    }

    private boolean trySetSystemTime(long targetMillis) {
        try {
            AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (am != null) {
                am.setTime(targetMillis);
            }
            if (Math.abs(System.currentTimeMillis() - targetMillis) < 3000L) {
                return true;
            }
        } catch (SecurityException e) {
            Log.w(TAG, "SET_TIME denied: " + e.getMessage());
        } catch (Throwable t) {
            Log.w(TAG, "AlarmManager.setTime failed: " + t.getMessage());
        }
        try {
            if (SystemClock.setCurrentTimeMillis(targetMillis)
                    && Math.abs(System.currentTimeMillis() - targetMillis) < 5000L) {
                return true;
            }
        } catch (SecurityException e) {
            Log.w(TAG, "SystemClock.setCurrentTimeMillis denied: " + e.getMessage());
        } catch (Throwable t) {
            Log.w(TAG, "SystemClock.setCurrentTimeMillis failed: " + t.getMessage());
        }
        return runRootSetTime(targetMillis);
    }

    static boolean runSuCommand(String command) {
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder("su", "-c", command);
            pb.redirectErrorStream(true);
            process = pb.start();
            InputStream is = process.getInputStream();
            StringBuilder out = new StringBuilder();
            byte[] buf = new byte[256];
            long deadline = SystemClock.elapsedRealtime() + 2500L;
            while (SystemClock.elapsedRealtime() < deadline) {
                while (is.available() > 0) {
                    int n = is.read(buf);
                    if (n > 0 && out.length() < 1024) {
                        out.append(new String(buf, 0, n, "UTF-8"));
                    }
                }
                try {
                    int exit = process.exitValue();
                    String lower = out.toString().toLowerCase(Locale.US);
                    return exit == 0
                            && !lower.contains("permission denied")
                            && !lower.contains("operation not permitted")
                            && !lower.contains("not found")
                            && !lower.contains("failed");
                } catch (IllegalThreadStateException e) {
                    try {
                        Thread.sleep(40L);
                    } catch (InterruptedException ignored) {
                    }
                }
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (process != null) {
                try {
                    process.destroy();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /** Parses "YYYY-MM-DD HH:MM" and applies the manual clock off the UI thread. */
    public void setManualDateTime(String payload) {
        String text = payload == null ? "" : payload.trim();
        if (!text.matches("^\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}$")) {
            postClockResult(new ClockResult(false, "Invalid date or time"));
            return;
        }
        int year;
        int month;
        int day;
        int hour;
        int minute;
        try {
            year = Integer.parseInt(text.substring(0, 4));
            month = Integer.parseInt(text.substring(5, 7));
            day = Integer.parseInt(text.substring(8, 10));
            hour = Integer.parseInt(text.substring(11, 13));
            minute = Integer.parseInt(text.substring(14, 16));
        } catch (NumberFormatException e) {
            postClockResult(new ClockResult(false, "Invalid date or time"));
            return;
        }
        if (year < 1970 || year > 2100 || month < 1 || month > 12
                || day < 1 || day > daysInMonth(year, month)
                || hour < 0 || hour > 23 || minute < 0 || minute > 59) {
            postClockResult(new ClockResult(false, "Invalid date or time"));
            return;
        }
        Calendar cal = Calendar.getInstance(getDisplayTimeZone(), Locale.US);
        cal.clear();
        cal.set(year, month - 1, day, hour, minute, 0);
        final long targetMillis = cal.getTimeInMillis();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final boolean ok = trySetSystemTime(targetMillis);
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (released) return;
                        if (ok) {
                            manualTimeSet = true;
                            gpsSyncSucceeded = false;
                        } else {
                            notifyStatus("Manual clock requires system permission");
                        }
                        notifyClockStateChanged();
                    }
                });
            }
        }, "manual-clock-set").start();
    }

    /**
     * Attempts offline GPS-to-RTC clock sync when enabled and the GNSS fix is trustworthy.
     * Rate-limited to at most once every 30 minutes, and once per boot after success.
     */
    public boolean maybeSyncClockFromGps(long gpsUtcMillis, float accuracyM) {
        if (released || !isAutoTimeEnabled() || manualTimeSet || !isGpsRtcSyncEnabled()) {
            return false;
        }
        if (!(accuracyM >= 0f) || accuracyM > GPS_SYNC_MAX_ACCURACY_M) return false;
        if (gpsUtcMillis < GPS_SYNC_MIN_VALID_UTC_MS) return false;
        if (gpsSyncSucceeded || gpsSyncInFlight) return false;
        long nowElapsed = SystemClock.elapsedRealtime();
        if (lastGpsSyncAttemptElapsed >= 0L
                && (nowElapsed - lastGpsSyncAttemptElapsed) < GPS_SYNC_RETRY_INTERVAL_MS) {
            return false;
        }
        long drift = Math.abs(gpsUtcMillis - System.currentTimeMillis());
        if (drift <= GPS_SYNC_MIN_DRIFT_MS) return false;

        lastGpsSyncAttemptElapsed = nowElapsed;
        gpsSyncInFlight = true;
        final long target = gpsUtcMillis;
        new Thread(new Runnable() {
            @Override
            public void run() {
                final boolean success = trySetSystemTime(target);
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        gpsSyncInFlight = false;
                        if (released) return;
                        if (success) {
                            gpsSyncSucceeded = true;
                            manualTimeSet = false;
                            notifyClockStateChanged();
                        }
                    }
                });
            }
        }, "gps-clock-sync").start();
        return true;
    }

    // ---------------------------------------------------------------- video apps

    public boolean launchVideoApp() {
        PackageManager pm = context.getPackageManager();
        for (String pkg : VIDEO_APP_PACKAGES) {
            try {
                Intent intent = pm.getLaunchIntentForPackage(pkg);
                if (intent == null) continue;
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(intent);
                return true;
            } catch (Exception e) {
                Log.w(TAG, "Unable to launch " + pkg + ": " + e.getMessage());
            }
        }
        Listener l = listener;
        if (l != null) l.onStatusMessage("No video app installed");
        return false;
    }

    // ---------------------------------------------------------------- detection & helpers

    private boolean detectNwdHardware() {
        if (isPackageInstalled("com.nwd.kernel")
                || isPackageInstalled(SETTING_SERVICE_PKG)
                || isPackageInstalled("com.bt.bc03")) {
            return true;
        }
        String platform = getSystemProperty("ro.board.platform").toLowerCase();
        if (platform.contains("sun8iw") || platform.contains("t3")) {
            return true;
        }
        String model = "";
        try {
            model = android.os.Build.MODEL;
        } catch (Throwable ignored) {
        }
        if (model == null) model = "";
        model = model.toLowerCase();
        return model.contains("k2001") || model.contains("nwd");
    }

    private boolean isPackageInstalled(String pkg) {
        try {
            context.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void putSystemInt(String key, int value) {
        try {
            Settings.System.putInt(context.getContentResolver(), key, value);
        } catch (Throwable ignored) {
        }
    }

    private static void invokeHardwareInt(String methodName, int value) {
        try {
            Class<?> hw = Class.forName("android.os.Hardware");
            Method method = hw.getMethod(methodName, int.class);
            method.invoke(null, value);
        } catch (Throwable ignored) {
        }
    }

    private static String getSystemProperty(String key) {
        try {
            Class<?> cls = Class.forName("android.os.SystemProperties");
            Method get = cls.getMethod("get", String.class);
            Object value = get.invoke(null, key);
            return value instanceof String ? (String) value : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static void setSystemProperty(String key, String value) {
        try {
            Class<?> cls = Class.forName("android.os.SystemProperties");
            Method set = cls.getMethod("set", String.class, String.class);
            set.invoke(null, key, value);
        } catch (Throwable ignored) {
        }
    }

    private static float clamp01(float value) {
        if (value < 0f) return 0f;
        if (value > 1f) return 1f;
        return value;
    }

    private static int clamp(int value, int min, int max) {
        if (value < min) return min;
        if (value > max) return max;
        return value;
    }

    public void release() {
        released = true;
        releaseFallbackAudioEffects();
        cancelVolumeClamp();
        mainHandler.removeCallbacksAndMessages(null);
        try {
            context.unregisterReceiver(keyReceiver);
        } catch (Exception ignored) {
        }
        try {
            context.unregisterReceiver(stateReceiver);
        } catch (Exception ignored) {
        }
        if (headlightObserver != null) {
            try {
                context.getContentResolver().unregisterContentObserver(headlightObserver);
            } catch (Exception ignored) {
            }
            headlightObserver = null;
        }
        if (settingServiceBound) {
            try {
                context.unbindService(settingServiceConnection);
            } catch (Exception ignored) {
            }
            settingServiceBound = false;
            settingFeature = null;
        }
        if (speedAlertTone != null) {
            try {
                speedAlertTone.release();
            } catch (Throwable ignored) {
            }
            speedAlertTone = null;
        }
    }
}
