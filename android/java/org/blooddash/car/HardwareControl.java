package org.blooddash.car;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.Window;
import android.view.WindowManager;

import java.io.InputStream;
import java.lang.reflect.Method;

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
        void onVolumeUp();
        void onVolumeDown();
        void onMuteToggle();
        void onVoiceDial();
        void onStatusMessage(String message);
    }

    private static final String TAG = "BloodDash";
    private static final String PREFS_NAME = "blood_dash_hardware";

    public static final String ACTION_SET_DISPLAY = "com.nwd.ACTION_SET_DISYPLAY";
    public static final String ACTION_SET_BACKLIGHT_SWITCH = "com.nwd.action.ACTION_SET_BACKLIGHT_SWITCH";
    public static final String ACTION_KEY_VALUE = "com.nwd.action.ACTION_KEY_VALUE";
    public static final String ACTION_SET_MUTE = "com.nwd.action.ACTION_SET_MUTE";
    public static final String ACTION_SETTING_SERVICE = "com.nwd.setting.service.ACTION_SETTING_SERVICE";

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
    private static final String PREF_AUTO_LAUNCH_CARPLAY = "auto_launch_carplay";
    private static final String PREF_ALLOW_DRIVING_VIDEO = "allow_driving_video";
    private static final String PREF_TOUCH_KEY_BEEP = "touch_key_beep";
    private static final String PREF_QUICK_WAKE = "quick_wake";
    private static final String PREF_AUTO_RECONNECT = "auto_reconnect";
    private static final String PREF_REVERSE_AUDIO_MODE = "reverse_audio_mode";
    private static final String PREF_REVERSE_MIRROR = "reverse_mirror";
    private static final String PREF_REVERSE_AUTO_SWITCH = "reverse_auto_switch";
    private static final String PREF_VOLUME_HUD_POS = "volume_hud_pos";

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

    private Object settingFeature = null;
    private boolean settingServiceBound = false;

    private final ServiceConnection settingServiceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            // Avoid raw Binder.transact with unverified transaction codes; use Stub reflection when present.
            try {
                Class<?> stub = Class.forName(SETTING_FEATURE_STUB);
                Method asInterface = stub.getMethod("asInterface", IBinder.class);
                settingFeature = asInterface.invoke(null, service);
            } catch (Throwable t) {
                settingFeature = null;
                Log.d(TAG, "SettingFeature stub unavailable, using broadcast/fallback paths: " + t.getMessage());
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            settingFeature = null;
        }
    };

    private final BroadcastReceiver keyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            if (intent == null) return;
            if (!ACTION_KEY_VALUE.equals(intent.getAction())) return;
            int key = readKeyValue(intent);
            int type = readKeyType(intent);
            handleHardwareKey(key, type);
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
        bindSettingService();
    }

    private void bindSettingService() {
        if (!isPackageInstalled(SETTING_SERVICE_PKG)) return;
        try {
            Intent intent = new Intent(ACTION_SETTING_SERVICE);
            intent.setPackage(SETTING_SERVICE_PKG);
            settingServiceBound = context.bindService(intent, settingServiceConnection, Context.BIND_AUTO_CREATE);
        } catch (Exception e) {
            settingServiceBound = false;
            Log.w(TAG, "Unable to bind setting service: " + e.getMessage());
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
        }
        if (channel == CHANNEL_MEDIA && !handledByBinder) {
            sendNwdVolume(fraction);
        }
    }

    public float getChannelVolume(int channel) {
        float fallback = (channel >= CHANNEL_MEDIA && channel <= CHANNEL_WAKE)
                ? DEFAULT_CHANNEL_VOLUMES[channel]
                : DEFAULT_CHANNEL_VOLUMES[CHANNEL_MEDIA];
        return prefs.getFloat(PREF_VOL_PREFIX + channel, fallback);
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
        Intent intent = new Intent(ACTION_SET_MUTE);
        intent.putExtra("extra_mute", nowMuted);
        context.sendBroadcast(intent);
        return nowMuted;
    }

    // ---------------------------------------------------------------- eq & sound stage

    /** Sets a 3-band EQ level (0=Bass, 1=Mid, 2=Treble), clamped to -12..+12 dB. */
    public void setEqBand(int band, int db) {
        if (band < 0 || band > 2) return;
        int clamped = clamp(db, EQ_MIN_DB, EQ_MAX_DB);
        prefs.edit().putInt(PREF_EQ_BAND_PREFIX + band, clamped).apply();
        // Verify exact SettingFeature EQ param types on T3 hardware before issuing Binder writes.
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

    // ---------------------------------------------------------------- brightness & display

    public void setBrightness(float fraction) {
        float clamped = clamp01(fraction);
        lastWindowBrightness = clamped;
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
    }

    /** Sets day backlight brightness (normalized 0.0..1.0). */
    public void setDayBrightness(float pct) {
        float clamped = clamp01(pct);
        int value = clamp(Math.round(clamped * 100f), 0, 100);
        prefs.edit().putFloat(PREF_DAY_BRIGHTNESS, clamped).apply();
        putSystemInt("mcu_back_light_day", value);
        invokeSettingFeature("setDayBackLight", new Class<?>[]{int.class}, value);
        setBrightness(clamped);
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
        putSystemInt("SYSTEM_LIGHT", enabled ? 1 : 0);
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
    }

    public boolean isScreenOff() {
        return screenOff;
    }

    /** Turns backlight off, pauses/mutes active audio, and attempts NWD standby/power-off. */
    public void shutDownUnit() {
        setScreenOff(true);

        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am != null) {
            if (am.isMusicActive()) {
                Listener l = listener;
                if (l != null) l.onMediaPause();
            }
            try {
                if (!am.isStreamMute(AudioManager.STREAM_MUSIC)) {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0);
                    Intent muteIntent = new Intent(ACTION_SET_MUTE);
                    muteIntent.putExtra("extra_mute", true);
                    context.sendBroadcast(muteIntent);
                }
            } catch (Throwable ignored) {
            }
        }

        if (isEmulator()) {
            notifyStatus("Shut down requested (emulator mock)");
            return;
        }
        notifyStatus("Shutting down");
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = runShutdownCommand();
                if (!ok) {
                    postStatus("Shut down failed (root unavailable)");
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

    /** Returns all 27 persisted settings in Blood `apply_persisted_settings` slot order. */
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
                getVolumeHudPos()
        };
    }

    /** Enforces persisted display, volume, driving and system settings on startup. */
    public void applyPersistedSettings() {
        final float activeBrightness = isNightDimEnabled() ? getNightBrightness() : getDayBrightness();
        Runnable uiApply = new Runnable() {
            @Override
            public void run() {
                try {
                    setBrightness(activeBrightness);
                } catch (Throwable t) {
                    Log.w(TAG, "Unable to apply startup brightness: " + t.getMessage());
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
            setHeadlightAutoDim(isHeadlightAutoDimEnabled());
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
        } catch (Throwable t) {
            Log.w(TAG, "Unable to apply persisted settings: " + t.getMessage());
        }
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
        mainHandler.removeCallbacksAndMessages(null);
        try {
            context.unregisterReceiver(keyReceiver);
        } catch (Exception ignored) {
        }
        if (settingServiceBound) {
            try {
                context.unbindService(settingServiceConnection);
            } catch (Exception ignored) {
            }
            settingServiceBound = false;
            settingFeature = null;
        }
    }
}
