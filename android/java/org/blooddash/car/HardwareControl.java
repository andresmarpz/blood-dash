package org.blooddash.car;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Log;
import android.view.Window;
import android.view.WindowManager;

import java.lang.reflect.Method;

/**
 * NWD hardware integration: volume, LCD backlight brightness, steering-wheel
 * keys and the smart video app launcher.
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

    public static final String ACTION_SET_DISPLAY = "com.nwd.ACTION_SET_DISYPLAY";
    public static final String ACTION_KEY_VALUE = "com.nwd.action.ACTION_KEY_VALUE";
    public static final String ACTION_SET_MUTE = "com.nwd.action.ACTION_SET_MUTE";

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
    private static final int CORE_INITIAL_VOLUME_PCT = 68;

    private static final String[] VIDEO_APP_PACKAGES = {
            "com.teamsmart.videomanager.tv",
            "com.liskovsoft.smarttubetv.beta",
            "com.liskovsoft.smarttubetv",
            "com.google.android.youtube",
            "org.schabi.newpipe"
    };

    private final Activity activity;
    private final Context context;
    private Listener listener;
    private boolean nwdHardware = false;
    private int lastNwdVolume = -1;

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
        this.nwdHardware = detectNwdHardware();
        this.lastNwdVolume = Math.round(CORE_INITIAL_VOLUME_PCT / 100.0f * NWD_MAX_VOLUME);
        IntentFilter filter = new IntentFilter(ACTION_KEY_VALUE);
        try {
            context.registerReceiver(keyReceiver, filter);
        } catch (Exception e) {
            Log.w(TAG, "Unable to register key receiver: " + e.getMessage());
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
        if (fraction < 0f) fraction = 0f;
        if (fraction > 1f) fraction = 1f;
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am != null) {
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int level = Math.round(max * fraction);
            if (level < 0) level = 0;
            if (level > max) level = max;
            am.setStreamVolume(AudioManager.STREAM_MUSIC, level, 0);
        }
        sendNwdVolume(fraction);
    }

    public void adjustVolumeByStep(int direction) {
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int current = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        int next = current + direction;
        if (next < 0) next = 0;
        if (next > max) next = max;
        if (next == current) return;
        float fraction = max > 0 ? (float) next / (float) max : 0f;
        setVolume(fraction);
    }

    private void sendNwdVolume(float fraction) {
        if (!nwdHardware) return;
        int target = Math.round(fraction * NWD_MAX_VOLUME);
        if (target < 0) target = 0;
        if (target > NWD_MAX_VOLUME) target = NWD_MAX_VOLUME;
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

    // ---------------------------------------------------------------- brightness

    public void setBrightness(float fraction) {
        if (fraction < 0f) fraction = 0f;
        if (fraction > 1f) fraction = 1f;

        Window window = activity.getWindow();
        if (window != null) {
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.screenBrightness = fraction;
            window.setAttributes(lp);
        }

        int value = Math.round(fraction * 100f);
        if (value < 0) value = 0;
        if (value > 100) value = 100;

        Intent intent = new Intent(ACTION_SET_DISPLAY);
        intent.putExtra("extra_param", "brightness");
        intent.putExtra("brightness", value);
        context.sendBroadcast(intent);

        try {
            Settings.System.putInt(context.getContentResolver(), "display_brightness", value);
        } catch (Exception ignored) {
        }
        try {
            Class<?> hw = Class.forName("android.os.Hardware");
            Method setLcdBrightness = hw.getMethod("setLcdBrightness", int.class);
            setLcdBrightness.invoke(null, value);
        } catch (Throwable ignored) {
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

    // ---------------------------------------------------------------- detection

    private boolean detectNwdHardware() {
        if (isPackageInstalled("com.nwd.kernel")
                || isPackageInstalled("com.nwd.setting.service")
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

    public void release() {
        try {
            context.unregisterReceiver(keyReceiver);
        } catch (Exception ignored) {
        }
    }
}
