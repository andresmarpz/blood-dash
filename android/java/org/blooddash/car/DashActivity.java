package org.blooddash.car;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.media.AudioManager;
import android.net.Uri;
import android.opengl.GLSurfaceView;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.AlarmClock;
import android.provider.Settings;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;

import java.util.Calendar;
import java.util.List;
import java.util.TimeZone;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

public class DashActivity extends Activity {
    private static final String TAG = "BloodDash";

    private static final int FONT_SLOTS = 3;
    private static final int FONT_W = 1024;
    private static final int FONT_H = 512;
    private static final int FONT_COLS = 16;
    private static final int FONT_CELL = 64;
    private static final float FONT_RASTER_PX = 48.0f;
    private static final int GLYPH_COUNT = 128;

    private static final int ICON_W = 512;
    private static final int ICON_H = 512;
    private static final int ICON_COLS = 8;
    private static final int ICON_CELL = 64;
    private static final int ICON_COUNT = 16;

    // Extra glyphs in atlas cells 95..127 (shared order with packages/core/text.blood & host.c).
    private static final int[] EXTRA_CODEPOINTS = {
            0x00B0, 0x2022, 0x2026, 0x2014, 0x2013, 0x00D7,
            0x2019, 0x201C, 0x201D, 0x2190, 0x2192, 0x2191,
            0x2193, 0x2665, 0x266A, 0x2713, 0x25B6, 0x2212,
            0x00B7, 0x00B1, 0x00E1, 0x00E9, 0x00ED, 0x00F3,
            0x00FA, 0x00F1, 0x00C1, 0x00C9, 0x00CD, 0x00D3,
            0x00DA, 0x00D1, 0x00FC
    };

    private static final int TOUCH_DOWN = 0;
    private static final int TOUCH_MOVE = 1;
    private static final int TOUCH_UP = 2;
    private static final int REQ_STORAGE_PERM = 1001;
    private static final int REQ_LOCATION_PERM = 1002;
    private static final long STATUS_TOAST_MS = 3000L;

    private static final String[] NEWPIPE_PACKAGES = {
            "org.schabi.newpipe",
            "org.polymorphicshade.newpipe"
    };
    private static final String[] MAPS_PACKAGES = {
            "com.google.android.apps.maps",
            "app.organicmaps",
            "net.osmand.plus",
            "net.osmand",
            "com.waze",
            "com.nwd.navi"
    };
    private static final String[] MUSIC_PACKAGES = {
            "com.nwd.music",
            "com.android.music",
            "com.google.android.music",
            "com.spotify.music",
            "org.videolan.vlc"
    };
    private static final String[] GALLERY_PACKAGES = {
            "com.android.gallery3d",
            "com.google.android.apps.photos",
            "com.simplemobiletools.gallery.pro"
    };
    private static final String[] CALENDAR_PACKAGES = {
            "com.android.calendar",
            "com.google.android.calendar"
    };
    private static final String[] CLOCK_PACKAGES = {
            "com.android.deskclock",
            "com.google.android.deskclock"
    };
    private static final String[] TERMINAL_PACKAGES = {
            "com.termux",
            "jackpal.androidterm",
            "com.android.terminal"
    };

    private static class FontAtlas {
        byte[] pixels;
        int w;
        int h;
        float[] advances;
        float ascent;
        float descent;
        float leading;
        float capHeight;
    }

    private GLSurfaceView glView;
    private final FontAtlas[] fontAtlases = new FontAtlas[FONT_SLOTS];
    private byte[] iconPixels;
    private final Calendar calendar = Calendar.getInstance();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private long lastFrameNs = 0;
    private volatile boolean surfaceReady = false;
    private volatile boolean destroyed = false;
    private boolean swallowTouchSequence = false;

    private BluetoothBridge bluetoothBridge;
    private CarPlayWatchdog carPlayWatchdog;
    private HardwareControl hardwareControl;
    private GpsMonitor gpsMonitor;
    private WifiBridge wifiBridge;
    private FilesBridge filesBridge;
    private AppManagerBridge appManagerBridge;
    private MediaSessionBridge mediaSessionBridge;
    private SystemHealthBridge healthBridge;
    private ObdBridge obdBridge;
    private int pendingFilesRootId = -1;
    private int pendingHealthAction = -1;
    private boolean lastMediaActive = false;
    private boolean lastMediaPlaying = false;
    private int lastMediaElapsed = -1;
    private int lastMediaDuration = -1;
    private String lastMediaTitle = null;
    private String lastMediaArtist = null;
    private String lastMediaApp = null;

    private int btState = 0;
    private int carplayState = 0;
    private boolean isPlaying = false;
    private int pairedCount = 0;
    private int activePairedIdx = -1;
    private String btDevice = "";
    private String trackTitle = "";
    private String trackArtist = "";
    private String statusToast = "";
    private String lastBridgeToast = null;
    private boolean activityResumed = false;
    private long lastClockKey = -1L;
    private String lastClockTimeZone = "";
    private String lastClockSyncLabel = "";
    private int lastClockTzOffset = Integer.MIN_VALUE;
    private int lastCallState = -1;
    private int lastCallElapsed = -1;
    private int lastCallMuted = -1;
    private int lastTrackElapsed = -1;
    private int lastTrackDuration = -1;
    private boolean startupLocationRequested = false;
    private boolean reverseCameraActive = false;
    private boolean btResumePending = false;
    private boolean btResumeScheduled = false;
    private long lastScvStepNs = 0L;
    private String lastTripHistory = null;
    private String lastParkedEncoded = null;

    private final Runnable btResumeRunnable = new Runnable() {
        @Override
        public void run() {
            btResumeScheduled = false;
            if (!btResumePending) return;
            btResumePending = false;
            if (bluetoothBridge != null && hardwareControl != null
                    && hardwareControl.isBtAutoResumeEnabled()
                    && bluetoothBridge.isConnected()) {
                bluetoothBridge.resumeForAccWake();
            }
        }
    };

    private final Runnable clearToastRunnable = new Runnable() {
        @Override
        public void run() {
            statusToast = "";
        }
    };

    private final BroadcastReceiver timeChangeReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String action = intent.getAction();
            if (Intent.ACTION_TIMEZONE_CHANGED.equals(action) && hardwareControl != null) {
                hardwareControl.onSystemTimezoneChanged();
            }
            boolean changed = pushClock();
            if (pushClockInfo()) {
                changed = true;
            }
            if (changed && surfaceReady) {
                drainActions();
            }
            if (changed && glView != null && surfaceReady) {
                glView.requestRender();
            }
        }
    };

    private final Runnable clockTicker = new Runnable() {
        @Override
        public void run() {
            boolean needsRender = pushClock();
            if (pushClockInfo()) {
                needsRender = true;
            }
            if (needsRender && surfaceReady) {
                drainActions();
            }
            boolean active = false;
            if (surfaceReady && bluetoothBridge != null) {
                int cs = bluetoothBridge.getCallState();
                int ce = bluetoothBridge.getCallElapsedSec();
                int cm = bluetoothBridge.isCallMuted() ? 1 : 0;
                if (cs == BluetoothBridge.CALL_ACTIVE) {
                    active = true;
                }
                if (cs != lastCallState || ce != lastCallElapsed || cm != lastCallMuted) {
                    nativeSetCall(cs, ce, cm);
                    lastCallState = cs;
                    lastCallElapsed = ce;
                    lastCallMuted = cm;
                    needsRender = true;
                }
                int te = bluetoothBridge.getTrackElapsedSec();
                int td = bluetoothBridge.getTrackDurationSec();
                if (bluetoothBridge.isPlaying() && td > 0 && te < td) {
                    active = true;
                }
                if (te != lastTrackElapsed || td != lastTrackDuration) {
                    nativeSetPlaybackPos(te, td);
                    lastTrackElapsed = te;
                    lastTrackDuration = td;
                    needsRender = true;
                }
            }
            if (surfaceReady && mediaSessionBridge != null) {
                mediaSessionBridge.refresh();
                if (pushMediaSessionState()) {
                    needsRender = true;
                }
                if (mediaSessionBridge.isActive() && mediaSessionBridge.isPlaying()) {
                    active = true;
                }
            }
            if (needsRender && glView != null && surfaceReady) {
                glView.requestRender();
            }
            mainHandler.postDelayed(this, active ? 1000L : 5000L);
        }
    };

    static {
        System.loadLibrary("blood_dash");
    }

    private native void nativeGLContextCreated();

    private native void nativeSetFontAtlas(
            int faceSlot, byte[] pixels, int w, int h,
            float[] advances, float ascent, float descent,
            float leading, float capHeight);

    private native void nativeSetIconAtlas(byte[] pixels, int w, int h);

    private native void nativeInit(int width, int height);

    private native int nativeFrame(long dtNs);

    private native int nativeTouch(int kind, float x, float y);

    private native int nativePopAction();

    private static native String nativePopCommand(int[] outCmdId);

    private native void nativeSetClock(int hour, int minute, int weekday, int month, int day);

    private native void nativeSetClockInfo(int tzOffsetMin);

    private native void nativeSetHeadlights(boolean on);

    private native void nativeSetDateTime(
            int hour, int minute, int weekday, int year, int month, int day);

    private native void nativeSetGps(int gpsState, float speedKmh, float tripKm, int tripMin, int avgKmh);

    private native void nativeStepScv(float dtS);

    private native void nativeSetTripMax(int maxKmh);

    private native void nativeSetGpsExtra(
            int latE5, int lonE5, int headingDeg,
            int altitudeM, int sats, long utcSec);

    private native void nativeSetSettings(int[] values);

    private native void nativeSetHealth(
            int ramUsedMb, int ramTotalMb, int zramMb,
            int storageFreeTenths, int storageTotalTenths,
            int cpuFreqMhz, int cpuTempC);

    private native void nativeSetAdbWifi(boolean enabled);

    private native void nativeOnHwKey(int keyCode, int keyType, long elapsedMs);

    private native void nativeSetObd(
            int connected, int batteryTenths, int coolantC, int rpm, int ecuSpeedKmh);

    private native void nativeSetState(
            int btState, int carplayState, int isPlaying,
            int pairedCount, int activePairedIdx,
            String btDevice, String trackTitle, String trackArtist, String toast);

    private native void nativeSetCarPlayMode(int wireless);

    private native void nativeSetString(int slot, String value);

    private native void nativeSetCall(int state, int elapsedSec, int muted);

    private native void nativeSetCallRoute(int onPhone);

    private native void nativeSetBt(
            int enabled, int autoAnswer, int scanning,
            int serialAvailable, int featureAvailable,
            int adapterAvailable, int serviceAvailable);

    private native void nativeShowVolumeHud(int pct, int muted);

    private native void nativeSetPlaybackPos(int elapsedSec, int durationSec);

    private native void nativeSetWifi(int enabled, int connected, int signal, int count, int savedMask, int connIdx);

    private native void nativeSetWifiExtra(
            int securedMask,
            int dbm0, int dbm1, int dbm2, int dbm3,
            int sig0, int sig1, int sig2, int sig3);

    private native void nativeFilesBegin(int rootId, int usbMounted, String subpath, String freeSpace);

    private native void nativeFilesPushEntry(int kindId, String name, String meta, int hostIdx);

    private native void nativeFilesCommit();

    private native int nativeFilesIsHostSelected(int hostIdx);

    private native void nativeFilesPaging(int page, int totalEntries);

    private native void nativeAppsBegin();

    private native void nativeAppsPushEntry(
            String label, String packageName, String versionName, String categoryTag,
            int isSystem, int isProtected, int favorite);

    private native void nativeAppsCommit();

    private native void nativeNotifsBegin(int accessGranted);

    private native void nativeNotifsPush(
            String key, String appName, String title, String text, String timeLabel, int clearable);

    private native void nativeNotifsCommit();

    private native void nativeSetReturnPillState(boolean granted);

    private native void nativeSetLocalMedia(boolean active, boolean playing, int elapsedSec, int durationSec);

    private native void nativeSetUsbState(boolean mounted);

    private native void nativeSetDefaultHome(boolean isDefault);

    private native int nativeWakeScreen();

    private native void nativeSetScreenOff(boolean off);

    private native void nativeSetBrightness(int pct);

    private native void nativeSetReverseActive(boolean active);

    private native int nativeNavBack();

    private native int nativeOnHomeResume();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD);
        hideSystemUI();
        getWindow().getDecorView().setOnSystemUiVisibilityChangeListener(
                new View.OnSystemUiVisibilityChangeListener() {
                    @Override
                    public void onSystemUiVisibilityChange(int visibility) {
                        if ((visibility & View.SYSTEM_UI_FLAG_FULLSCREEN) == 0) {
                            hideSystemUI();
                        }
                    }
                });

        buildFontAtlases();
        buildIconAtlas();
        initControllers();
        IntentFilter timeFilter = new IntentFilter();
        timeFilter.addAction(Intent.ACTION_TIME_TICK);
        timeFilter.addAction(Intent.ACTION_TIME_CHANGED);
        timeFilter.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        try {
            registerReceiver(timeChangeReceiver, timeFilter);
        } catch (Exception e) {
            Log.w(TAG, "Unable to register time receiver: " + e.getMessage());
        }

        glView = new GLSurfaceView(this);
        glView.setEGLContextClientVersion(2);
        glView.setPreserveEGLContextOnPause(true);
        glView.setRenderer(new GLSurfaceView.Renderer() {
            @Override
            public void onSurfaceCreated(GL10 gl, EGLConfig config) {
                nativeGLContextCreated();
            }

            @Override
            public void onSurfaceChanged(GL10 gl, int width, int height) {
                lastFrameNs = 0;
                for (int i = 0; i < FONT_SLOTS; i++) {
                    FontAtlas fa = fontAtlases[i];
                    if (fa != null) {
                        nativeSetFontAtlas(i, fa.pixels, fa.w, fa.h,
                                fa.advances, fa.ascent, fa.descent, fa.leading, fa.capHeight);
                    }
                }
                if (iconPixels != null) {
                    nativeSetIconAtlas(iconPixels, ICON_W, ICON_H);
                }
                nativeInit(width, height);
                // Seed real clock, timezone offset, headlights, and cached volatile GPS
                // coordinates before nativeSetSettings so display automation evaluates
                // cleanly on cold boot without touching main-thread cache fields or
                // exposing surfaceReady before settings are loaded.
                long nowMs = System.currentTimeMillis();
                TimeZone tz = hardwareControl != null
                        ? hardwareControl.getDisplayTimeZone()
                        : TimeZone.getDefault();
                Calendar initCal = Calendar.getInstance(tz);
                initCal.setTimeInMillis(nowMs);
                nativeSetDateTime(
                        initCal.get(Calendar.HOUR_OF_DAY),
                        initCal.get(Calendar.MINUTE),
                        initCal.get(Calendar.DAY_OF_WEEK) - Calendar.SUNDAY,
                        initCal.get(Calendar.YEAR),
                        initCal.get(Calendar.MONTH) + 1,
                        initCal.get(Calendar.DAY_OF_MONTH));
                nativeSetClockInfo(tz.getOffset(nowMs) / 60000);
                if (gpsMonitor != null) {
                    nativeSetGpsExtra(gpsMonitor.getLatE5(), gpsMonitor.getLonE5(), -1, 0, 0, 0);
                }
                if (hardwareControl != null) {
                    nativeSetHeadlights(hardwareControl.isHeadlightOn());
                    nativeSetSettings(hardwareControl.snapshotSettings());
                }
                surfaceReady = true;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed || !surfaceReady) return;
                        lastScvStepNs = 0L;
                        pushClock();
                        pushClockInfo();
                        pushState();
                        pushGpsState();
                        pushTripData();
                        if (hardwareControl != null) {
                            nativeSetString(28, hardwareControl.getShortcutsSerialized());
                            nativeSetString(37, hardwareControl.getKeymapSerialized());
                            nativeSetString(38, String.valueOf(hardwareControl.getAudioSource()));
                            nativeSetHeadlights(hardwareControl.isHeadlightOn());
                        }
                        if (obdBridge != null && obdBridge.isConnected()) {
                            nativeSetObd(
                                    1,
                                    obdBridge.getBatteryTenths(),
                                    obdBridge.getCoolantC(),
                                    obdBridge.getRpm(),
                                    obdBridge.getEcuSpeedKmh());
                        } else {
                            nativeSetObd(0, 0, -100, 0, 0);
                        }
                        if (statusToast.length() > 0) {
                            nativeSetString(3, statusToast);
                        }
                        if (appManagerBridge != null) appManagerBridge.onResume();
                        if (mediaSessionBridge != null) mediaSessionBridge.refresh();
                        pushNotifications();
                        pushMediaSessionState();
                        syncReturnPillOverlay();
                        if (healthBridge != null) healthBridge.pushAll();
                        drainActions();
                    }
                });
            }

            @Override
            public void onDrawFrame(GL10 gl) {
                long now = SystemClock.elapsedRealtimeNanos();
                long dt = lastFrameNs == 0 ? 16_666_667L : (now - lastFrameNs);
                lastFrameNs = now;
                if (dt < 1_000_000L) dt = 1_000_000L;
                if (dt > 50_000_000L) dt = 50_000_000L;

                int flags = nativeFrame(dt);
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    drainActions();
                } else {
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!destroyed && surfaceReady) drainActions();
                        }
                    });
                }
                if ((flags & 2) != 0) {
                    glView.requestRender();
                } else {
                    lastFrameNs = 0;
                }
            }
        });
        glView.setRenderMode(GLSurfaceView.RENDERMODE_WHEN_DIRTY);

        glView.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                int action = event.getActionMasked();
                if (hardwareControl != null && hardwareControl.isScreenOff()) {
                    if (action == MotionEvent.ACTION_DOWN) {
                        swallowTouchSequence = true;
                        hardwareControl.setScreenOff(false);
                        nativeSetScreenOff(false);
                        if (glView != null) {
                            glView.requestRender();
                        }
                    } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                        swallowTouchSequence = false;
                    }
                    return true;
                }
                if (swallowTouchSequence) {
                    if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                        swallowTouchSequence = false;
                    }
                    return true;
                }
                int kind;
                switch (action) {
                    case MotionEvent.ACTION_DOWN:
                        kind = TOUCH_DOWN;
                        break;
                    case MotionEvent.ACTION_MOVE:
                        kind = TOUCH_MOVE;
                        break;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        kind = TOUCH_UP;
                        break;
                    default:
                        return true;
                }
                nativeTouch(kind, event.getX(), event.getY());
                drainActions();
                if (glView != null) {
                    glView.requestRender();
                }
                return true;
            }
        });

        setContentView(glView);
    }

    private void drainActions() {
        int guard = 0;
        while (guard < 16) {
            int code = nativePopAction();
            if (code == 0) break;
            handleAction(code);
            guard++;
        }
        int cmdGuard = 0;
        int[] outCmdId = new int[1];
        while (cmdGuard < 32) {
            outCmdId[0] = 0;
            String payload = nativePopCommand(outCmdId);
            if (payload == null) break;
            handleCommand(outCmdId[0], payload);
            cmdGuard++;
        }
    }

    private void handleCommand(int cmdId, String payload) {
        if (payload == null) return;
        // Never log payload: Wi-Fi and Bluetooth payloads may contain credentials or PINs.
        if (cmdId == 0) return;
        if (hardwareControl != null) {
            if (cmdId == HardwareControl.CMD_SET_DATETIME) {
                hardwareControl.setManualDateTime(payload);
                refreshClockFromHost();
                return;
            }
            if (cmdId == HardwareControl.CMD_SET_TIMEZONE) {
                hardwareControl.setTimezoneId(payload);
                refreshClockFromHost();
                return;
            }
            if (cmdId == HardwareControl.CMD_SET_SHORTCUTS) {
                hardwareControl.setShortcutsSerialized(payload);
                nativeSetString(28, hardwareControl.getShortcutsSerialized());
                return;
            }
            if (cmdId == HardwareControl.CMD_SET_KEYMAP) {
                hardwareControl.setKeymapSerialized(payload);
                nativeSetString(37, hardwareControl.getKeymapSerialized());
                if (glView != null && surfaceReady) glView.requestRender();
                return;
            }
        }
        if (cmdId == NotificationBridge.CMD_NOTIF_DISMISS) {
            NotificationBridge.dismissByKey(payload);
            pushNotifications();
            if (glView != null) glView.requestRender();
            return;
        }
        if (wifiBridge != null) {
            if (cmdId == WifiBridge.CMD_WIFI_CONNECT_WPA || cmdId == WifiBridge.CMD_WIFI_CONNECT_HIDDEN) {
                int sep = payload.indexOf('\n');
                if (sep > 0) {
                    String ssid = payload.substring(0, sep);
                    String password = payload.substring(sep + 1);
                    if (cmdId == WifiBridge.CMD_WIFI_CONNECT_WPA) {
                        wifiBridge.connectWpa(ssid, password);
                    } else {
                        wifiBridge.connectHidden(ssid, password);
                    }
                }
                return;
            }
            if (cmdId == WifiBridge.CMD_WIFI_FORGET_SAVED) {
                wifiBridge.forgetNetwork(payload);
                return;
            }
            if (cmdId == WifiBridge.CMD_WIFI_CONNECT_SAVED) {
                wifiBridge.connectSaved(payload);
                return;
            }
            if (cmdId == WifiBridge.CMD_WIFI_DISCONNECT) {
                wifiBridge.disconnectCurrent();
                return;
            }
        }
        if (appManagerBridge != null && appManagerBridge.handleCommand(cmdId, payload)) {
            return;
        }
        if (filesBridge != null) {
            if (cmdId == FilesBridge.CMD_FILES_MKDIR) {
                filesBridge.createFolder(payload);
                return;
            }
            if (cmdId == FilesBridge.CMD_FILES_RENAME) {
                int sep = payload.indexOf('\n');
                if (sep > 0) {
                    try {
                        int hostIdx = Integer.parseInt(payload.substring(0, sep));
                        filesBridge.renameEntry(hostIdx, payload.substring(sep + 1));
                    } catch (NumberFormatException ignored) {
                    }
                }
                return;
            }
        }
        if (bluetoothBridge != null) {
            if (cmdId == BluetoothBridge.CMD_BT_PAIR_DEVICE) {
                bluetoothBridge.pairDevice(payload);
                return;
            }
            if (cmdId == BluetoothBridge.CMD_BT_SET_NAME) {
                bluetoothBridge.setDeviceName(payload);
                return;
            }
            if (cmdId == BluetoothBridge.CMD_BT_SET_PIN) {
                bluetoothBridge.setPin(payload);
                return;
            }
            if (cmdId == BluetoothBridge.CMD_BT_SET_PREFERRED) {
                bluetoothBridge.setPreferredMac(payload);
                return;
            }
            if (cmdId == BluetoothBridge.CMD_BT_SEND_DTMF) {
                bluetoothBridge.sendDtmf(payload);
                return;
            }
        }
    }

    private boolean pushClock() {
        if (!surfaceReady) return false;
        Calendar cal = hardwareControl != null
                ? Calendar.getInstance(hardwareControl.getDisplayTimeZone())
                : calendar;
        cal.setTimeInMillis(System.currentTimeMillis());
        int hour = cal.get(Calendar.HOUR_OF_DAY);
        int minute = cal.get(Calendar.MINUTE);
        int weekday = cal.get(Calendar.DAY_OF_WEEK) - Calendar.SUNDAY; // 0=Sun..6=Sat
        int year = cal.get(Calendar.YEAR);
        int month = cal.get(Calendar.MONTH) + 1;                       // 1..12
        int day = cal.get(Calendar.DAY_OF_MONTH);
        long key = (((((year * 16L + month) * 32L + day) * 8L + weekday) * 24L + hour) * 60L) + minute;
        if (key == lastClockKey) return false;
        lastClockKey = key;
        nativeSetDateTime(hour, minute, weekday, year, month, day);
        return true;
    }

    /** Drops cached clock/label keys so the real host clock is always re-sent to Blood. */
    private void refreshClockFromHost() {
        lastClockKey = -1L;
        lastClockSyncLabel = "";
        lastClockTzOffset = Integer.MIN_VALUE;
        boolean changed = pushClock();
        if (pushClockInfo()) changed = true;
        if (changed && surfaceReady) drainActions();
        if (changed && glView != null && surfaceReady) glView.requestRender();
    }

    private boolean pushClockInfo() {
        if (!surfaceReady) return false;
        String tzId = hardwareControl != null
                ? hardwareControl.getDisplayTimeZoneId()
                : TimeZone.getDefault().getID();
        String label = hardwareControl != null
                ? hardwareControl.getClockSyncLabel()
                : "Network";
        boolean changed = false;
        if (!tzId.equals(lastClockTimeZone)) {
            lastClockTimeZone = tzId;
            nativeSetString(24, tzId);
            changed = true;
        }
        if (!label.equals(lastClockSyncLabel)) {
            lastClockSyncLabel = label;
            nativeSetString(25, label);
            changed = true;
        }
        int tzOffsetMin;
        if (hardwareControl != null) {
            tzOffsetMin = hardwareControl.getDisplayTimeZone()
                    .getOffset(System.currentTimeMillis()) / 60000;
        } else {
            tzOffsetMin = TimeZone.getDefault()
                    .getOffset(System.currentTimeMillis()) / 60000;
        }
        if (tzOffsetMin != lastClockTzOffset) {
            lastClockTzOffset = tzOffsetMin;
            nativeSetClockInfo(tzOffsetMin);
            changed = true;
        }
        return changed;
    }

    private void initControllers() {
        bluetoothBridge = new BluetoothBridge(this);
        carPlayWatchdog = new CarPlayWatchdog(this);
        carPlayWatchdog.setBluetoothBridge(bluetoothBridge);
        hardwareControl = new HardwareControl(this);
        obdBridge = new ObdBridge(this);
        obdBridge.setListener(new ObdBridge.Listener() {
            @Override
            public void onState(final boolean connected, final int batteryTenths, final int coolantC,
                                final int rpm, final int ecuSpeedKmh) {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed) return;
                        if (surfaceReady) {
                            nativeSetObd(connected ? 1 : 0, batteryTenths, coolantC, rpm, ecuSpeedKmh);
                            if (glView != null) glView.requestRender();
                        }
                    }
                });
            }

            @Override
            public void onDtcs(final String codes) {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed) return;
                        if (surfaceReady) {
                            nativeSetString(39, codes == null ? "" : codes);
                            if (glView != null) glView.requestRender();
                        }
                    }
                });
            }

            @Override
            public void onStatusMessage(final String message) {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed) return;
                        showStatusToast(message);
                        if (glView != null && surfaceReady) glView.requestRender();
                    }
                });
            }
        });
        healthBridge = new SystemHealthBridge(this);
        healthBridge.setHardwareControl(hardwareControl);
        hardwareControl.setHealthBridge(healthBridge);
        healthBridge.setListener(new SystemHealthBridge.Listener() {
            @Override
            public void onTelemetry(
                    int ramUsedMb, int ramTotalMb, int zramMb,
                    int storageFreeTenths, int storageTotalTenths,
                    int cpuFreqMhz, int cpuTempC) {
                if (!surfaceReady) return;
                nativeSetHealth(
                        ramUsedMb, ramTotalMb, zramMb,
                        storageFreeTenths, storageTotalTenths,
                        cpuFreqMhz, cpuTempC);
                if (glView != null) glView.requestRender();
            }

            @Override
            public void onHardwareInfo(String device, String androidAbi, String kernel, String appVersion) {
                if (!surfaceReady) return;
                nativeSetString(32, device);
                nativeSetString(33, androidAbi);
                nativeSetString(34, kernel);
                nativeSetString(35, appVersion);
                if (glView != null) glView.requestRender();
            }

            @Override
            public void onWifiIp(String ip) {
                if (!surfaceReady) return;
                nativeSetString(36, ip);
                if (glView != null) glView.requestRender();
            }

            @Override
            public void onAdbWifiState(boolean enabled) {
                if (!surfaceReady) return;
                nativeSetAdbWifi(enabled);
                if (glView != null) glView.requestRender();
            }

            @Override
            public void onStatusMessage(String message) {
                showStatusToast(message);
                if (glView != null) glView.requestRender();
            }

            @Override
            public void onSettingsRestored(int[] values, String shortcuts, String timezoneOverride, String keymap) {
                if (hardwareControl == null) return;
                hardwareControl.applyRestoredSettings(values, shortcuts, timezoneOverride);
                if (keymap != null) hardwareControl.setKeymapSerialized(keymap);
                if (!surfaceReady) return;
                nativeSetSettings(hardwareControl.snapshotSettings());
                nativeSetString(28, hardwareControl.getShortcutsSerialized());
                nativeSetString(37, hardwareControl.getKeymapSerialized());
                if (bluetoothBridge != null) {
                    bluetoothBridge.setAutoReconnect(hardwareControl.isAutoReconnectEnabled());
                }
                if (carPlayWatchdog != null) {
                    carPlayWatchdog.setAutoLaunchCarPlay(hardwareControl.isAutoLaunchCarPlayEnabled());
                }
                syncReturnPillOverlay();
                refreshClockFromHost();
                if (glView != null) glView.requestRender();
            }
        });
        bluetoothBridge.setAutoReconnect(hardwareControl.isAutoReconnectEnabled());
        carPlayWatchdog.setAutoLaunchCarPlay(hardwareControl.isAutoLaunchCarPlayEnabled());
        hardwareControl.applyPersistedSettings();

        bluetoothBridge.setListener(new BluetoothBridge.Listener() {
            @Override
            public void onBluetoothStateChanged() {
                pushState();
                if (carPlayWatchdog != null) {
                    carPlayWatchdog.onBluetoothStateChanged(bluetoothBridge.getBtState());
                }
                if (btResumePending && !btResumeScheduled && bluetoothBridge.isConnected()) {
                    btResumeScheduled = true;
                    mainHandler.postDelayed(btResumeRunnable, 3000L);
                }
            }
        });

        carPlayWatchdog.setListener(new CarPlayWatchdog.Listener() {
            @Override
            public void onCarPlayStateChanged(int state) {
                pushState();
            }

            @Override
            public void onCarPlayModeChanged() {
                pushState();
            }

            @Override
            public void onStatusMessage(String message) {
                showStatusToast(message);
            }
        });

        hardwareControl.setListener(new HardwareControl.Listener() {
            @Override
            public void onMediaNext() { mediaNext(); }
            @Override
            public void onMediaPrevious() { mediaPrevious(); }
            @Override
            public void onMediaPlayPause() { mediaPlayPause(); }
            @Override
            public void onMediaPlay() { mediaPlay(); }
            @Override
            public void onMediaPause() { mediaPause(); }
            @Override
            public void onHardwareKey(int keyCode, int keyType) {
                if (!surfaceReady) return;
                nativeOnHwKey(keyCode, keyType, SystemClock.elapsedRealtime());
                drainActions();
                if (glView != null) glView.requestRender();
            }
            @Override
            public void onVolumeUp() {
                int pct = hardwareControl.adjustVolumeByStep(1);
                showVolumeHud(pct, false);
            }
            @Override
            public void onVolumeDown() {
                int pct = hardwareControl.adjustVolumeByStep(-1);
                showVolumeHud(pct, false);
            }
            @Override
            public void onMuteToggle() {
                boolean muted = hardwareControl.toggleMute();
                showVolumeHud(hardwareControl.getBaseMediaVolumePct(), muted, false);
            }
            @Override
            public void onVoiceDial() {
                if (bluetoothBridge != null) bluetoothBridge.voiceDial();
            }
            @Override
            public void onStatusMessage(String message) {
                showStatusToast(message);
            }
            @Override
            public void onWakeRequested() {
                wakeScreenFromHardware();
            }
            @Override
            public void onReverseStateChanged(boolean active) {
                reverseCameraActive = active;
                nativeSetReverseActive(active);
                if (active) {
                    mainHandler.removeCallbacks(clearToastRunnable);
                    statusToast = "";
                }
                syncReturnPillOverlay();
                if (glView != null) {
                    glView.requestRender();
                }
            }
            @Override
            public void onVolumeChanged(int pct, boolean muted, boolean rebaseScv) {
                showVolumeHud(pct, muted, rebaseScv);
            }
            @Override
            public void onScreenOffChanged(boolean off) {
                nativeSetScreenOff(off);
                if (glView != null) {
                    glView.requestRender();
                }
            }
            @Override
            public void onBrightnessChanged(int pct) {
                nativeSetBrightness(pct);
                if (glView != null) {
                    glView.requestRender();
                }
            }
            @Override
            public void onClockStateChanged() {
                refreshClockFromHost();
            }
            @Override
            public void onHeadlightsChanged(boolean on) {
                nativeSetHeadlights(on);
                if (surfaceReady) {
                    drainActions();
                }
                if (glView != null) {
                    glView.requestRender();
                }
            }
            @Override
            public void onTripDataChanged() {
                pushTripData();
            }
            @Override
            public void onAccOn(boolean resumeBluetooth) {
                btResumePending = resumeBluetooth;
                mainHandler.removeCallbacks(btResumeRunnable);
                btResumeScheduled = false;
                if (resumeBluetooth && bluetoothBridge != null && bluetoothBridge.isConnected()) {
                    btResumeScheduled = true;
                    mainHandler.postDelayed(btResumeRunnable, 3000L);
                }
            }
            @Override
            public void onAccOff() {
                btResumePending = false;
                btResumeScheduled = false;
                mainHandler.removeCallbacks(btResumeRunnable);
            }
        });

        bluetoothBridge.start();
        carPlayWatchdog.start();

        gpsMonitor = new GpsMonitor(this);
        gpsMonitor.setListener(new GpsMonitor.Listener() {
            @Override
            public void onGpsUpdated() {
                if (hardwareControl != null && gpsMonitor != null && gpsMonitor.isFreshFix()) {
                    long utcMs = gpsMonitor.getUtcEpochMs();
                    if (utcMs > 0L) {
                        hardwareControl.maybeSyncClockFromGps(utcMs, gpsMonitor.getAccuracyM());
                    }
                }
                pushGpsState();
                if (surfaceReady) {
                    drainActions();
                }
            }
        });
        hardwareControl.setAccContext(gpsMonitor, bluetoothBridge);
        hardwareControl.handleColdBootAcc();
        gpsMonitor.start();

        wifiBridge = new WifiBridge(this);
        wifiBridge.setListener(new WifiBridge.Listener() {
            @Override
            public void onWifiStateChanged() {
                pushState();
            }

            @Override
            public void onWifiMessage(String message) {
                showStatusToast(message);
            }
        });
        wifiBridge.start();

        filesBridge = new FilesBridge(this);
        filesBridge.setSink(new FilesBridge.Sink() {
            @Override
            public void begin(int rootId, boolean usbMounted, String subpath, String freeSpace) {
                if (surfaceReady) {
                    nativeFilesBegin(rootId, usbMounted ? 1 : 0, subpath, freeSpace);
                }
            }

            @Override
            public void paging(int page, int totalEntries) {
                if (surfaceReady) {
                    nativeFilesPaging(page, totalEntries);
                }
            }

            @Override
            public void pushEntry(int kindId, String name, String meta, int hostIdx) {
                if (surfaceReady) {
                    nativeFilesPushEntry(kindId, name, meta, hostIdx);
                }
            }

            @Override
            public void commit() {
                if (surfaceReady) {
                    nativeFilesCommit();
                    if (glView != null) glView.requestRender();
                }
            }

            @Override
            public boolean isHostSelected(int hostIdx) {
                return surfaceReady && nativeFilesIsHostSelected(hostIdx) != 0;
            }

            @Override
            public void onStatusMessage(String message) {
                showStatusToast(message);
            }

            @Override
            public void onUsbStateChanged(boolean mounted) {
                if (surfaceReady) {
                    nativeSetUsbState(mounted);
                    if (glView != null) glView.requestRender();
                }
            }
        });
        filesBridge.start();

        appManagerBridge = new AppManagerBridge(this);
        appManagerBridge.setSink(new AppManagerBridge.Sink() {
            @Override
            public void begin() {
                if (surfaceReady) nativeAppsBegin();
            }

            @Override
            public void pushEntry(
                    String label, String packageName, String versionName, String categoryTag,
                    boolean isSystem, boolean isProtected, boolean favorite) {
                if (surfaceReady) {
                    nativeAppsPushEntry(label, packageName, versionName, categoryTag,
                            isSystem ? 1 : 0, isProtected ? 1 : 0, favorite ? 1 : 0);
                }
            }

            @Override
            public void commit() {
                if (surfaceReady) {
                    nativeAppsCommit();
                    if (glView != null) glView.requestRender();
                }
            }

            @Override
            public void onDefaultHomeChanged(boolean isDefault) {
                if (surfaceReady) {
                    nativeSetDefaultHome(isDefault);
                    if (glView != null) glView.requestRender();
                }
            }

            @Override
            public void onStatusMessage(String message) {
                showStatusToast(message);
            }
        });
        appManagerBridge.start();

        NotificationBridge.setChangeListener(new Runnable() {
            @Override
            public void run() {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed || !surfaceReady) return;
                        pushNotifications();
                        if (glView != null) glView.requestRender();
                    }
                });
            }
        });
        mediaSessionBridge = new MediaSessionBridge(this);
        mediaSessionBridge.setListener(new MediaSessionBridge.Listener() {
            @Override
            public void onMediaSessionChanged() {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed || !surfaceReady) return;
                        if (pushMediaSessionState() && glView != null) {
                            glView.requestRender();
                        }
                    }
                });
            }
        });
        mediaSessionBridge.start();
    }

    private boolean pushMediaSessionState() {
        if (!surfaceReady || mediaSessionBridge == null) return false;
        boolean active = mediaSessionBridge.isActive();
        boolean playing = mediaSessionBridge.isPlaying();
        int elapsed = mediaSessionBridge.getElapsedSec();
        int duration = mediaSessionBridge.getDurationSec();
        String title = mediaSessionBridge.getTitle();
        String artist = mediaSessionBridge.getArtist();
        String app = mediaSessionBridge.getAppName();
        boolean changed = false;
        if (active != lastMediaActive
                || playing != lastMediaPlaying
                || elapsed != lastMediaElapsed
                || duration != lastMediaDuration) {
            nativeSetLocalMedia(active, playing, elapsed, duration);
            lastMediaActive = active;
            lastMediaPlaying = playing;
            lastMediaElapsed = elapsed;
            lastMediaDuration = duration;
            changed = true;
        }
        if (lastMediaTitle == null || !lastMediaTitle.equals(title)) {
            lastMediaTitle = title;
            nativeSetString(29, title);
            changed = true;
        }
        if (lastMediaArtist == null || !lastMediaArtist.equals(artist)) {
            lastMediaArtist = artist;
            nativeSetString(30, artist);
            changed = true;
        }
        if (lastMediaApp == null || !lastMediaApp.equals(app)) {
            lastMediaApp = app;
            nativeSetString(31, app);
            changed = true;
        }
        return changed;
    }

    private void pushNotifications() {
        if (!surfaceReady) return;
        boolean access = NotificationBridge.isAccessEnabled(this);
        nativeNotifsBegin(access ? 1 : 0);
        List<NotificationBridge.Entry> entries = NotificationBridge.snapshot();
        for (NotificationBridge.Entry entry : entries) {
            nativeNotifsPush(
                    entry.key,
                    entry.appName,
                    entry.title,
                    entry.text,
                    entry.timeLabel,
                    entry.clearable ? 1 : 0);
        }
        nativeNotifsCommit();
    }

    private void syncReturnPillOverlay() {
        boolean permitted = OverlayService.hasOverlayPermission(this);
        if (surfaceReady) {
            nativeSetReturnPillState(permitted);
        }
        boolean enabled = hardwareControl != null && hardwareControl.isReturnPillEnabled();
        boolean shouldShow = enabled && permitted && !activityResumed && !reverseCameraActive;
        if (shouldShow) {
            OverlayService.show(this);
        } else {
            OverlayService.hide(this);
        }
        if (surfaceReady && activityResumed && glView != null) {
            glView.requestRender();
        }
    }

    private void pushGpsState() {
        if (!surfaceReady || gpsMonitor == null) return;
        int st = gpsMonitor.getState();
        float speed = st >= GpsMonitor.STATE_ACQUIRING ? 0f : gpsMonitor.getSpeedKmh();
        nativeSetGps(st, speed, gpsMonitor.getTripKm(),
                gpsMonitor.getTripMinutes(), gpsMonitor.getAvgSpeedKmh());
        nativeSetTripMax(gpsMonitor.getMaxSpeedKmh());
        nativeSetGpsExtra(gpsMonitor.getLatE5(), gpsMonitor.getLonE5(),
                gpsMonitor.getHeadingDeg(), gpsMonitor.getAltitudeM(),
                gpsMonitor.getSatellites(), gpsMonitor.getUtcEpochSec());
        long nowNs = SystemClock.elapsedRealtimeNanos();
        float scvDtS = 0f;
        if (lastScvStepNs > 0L && nowNs > lastScvStepNs) {
            double dt = (nowNs - lastScvStepNs) / 1_000_000_000.0;
            if (dt > 10.0) dt = 10.0;
            scvDtS = (float) dt;
        }
        lastScvStepNs = nowNs;
        nativeStepScv(scvDtS);
        if (glView != null) glView.requestRender();
    }

    private void pushTripData() {
        if (!surfaceReady || hardwareControl == null) return;
        String history = hardwareControl.getTripHistorySerialized();
        if (lastTripHistory == null || !history.equals(lastTripHistory)) {
            lastTripHistory = history;
            nativeSetString(26, history);
        }
        String parked = hardwareControl.getParkedEncoded();
        if (lastParkedEncoded == null || !parked.equals(lastParkedEncoded)) {
            lastParkedEncoded = parked;
            nativeSetString(27, parked);
        }
        if (glView != null) glView.requestRender();
    }

    private boolean hasFineLocationPermission() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestFineLocationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
        if (hasFineLocationPermission()) return;
        requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, REQ_LOCATION_PERM);
    }

    private void showVolumeHud(int pct, boolean muted) {
        showVolumeHud(pct, muted, true);
    }

    private void showVolumeHud(int pct, boolean muted, boolean rebaseScv) {
        if (reverseCameraActive) return;
        if (surfaceReady) {
            int mutedFlags = (muted ? 1 : 0) | (rebaseScv ? 0 : 2);
            nativeShowVolumeHud(pct, mutedFlags);
        }
        if (glView != null) {
            glView.requestRender();
        }
    }

    private void wakeScreenFromHardware() {
        if (hardwareControl != null && hardwareControl.isScreenOff()) {
            hardwareControl.setScreenOff(false);
            nativeSetScreenOff(false);
        }
        nativeWakeScreen();
        drainActions();
        if (glView != null) {
            glView.requestRender();
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (hardwareControl != null && hardwareControl.isScreenOff()) {
            wakeScreenFromHardware();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (hardwareControl != null) {
                int pct = hardwareControl.adjustVolumeByStep(1);
                showVolumeHud(pct, false);
            }
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (hardwareControl != null) {
                int pct = hardwareControl.adjustVolumeByStep(-1);
                showVolumeHud(pct, false);
            }
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_MUTE) {
            if (hardwareControl != null) {
                boolean muted = hardwareControl.toggleMute();
                showVolumeHud(hardwareControl.getBaseMediaVolumePct(), muted, false);
            }
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public void onBackPressed() {
        if (hardwareControl != null && hardwareControl.isScreenOff()) {
            hardwareControl.setScreenOff(false);
            nativeSetScreenOff(false);
            if (glView != null) {
                glView.requestRender();
            }
            return;
        }
        nativeNavBack();
        drainActions();
        if (glView != null) {
            glView.requestRender();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (hardwareControl != null && hardwareControl.isScreenOff()) {
            hardwareControl.setScreenOff(false);
        }
        nativeOnHomeResume();
        OverlayService.hide(this);
        if (appManagerBridge != null) appManagerBridge.onResume();
        drainActions();
        if (glView != null) {
            glView.requestRender();
        }
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP
                || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                || keyCode == KeyEvent.KEYCODE_VOLUME_MUTE) {
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    private void showStatusToast(String message) {
        if (reverseCameraActive) return;
        mainHandler.removeCallbacks(clearToastRunnable);
        statusToast = message == null ? "" : message;
        if (statusToast.length() > 0) {
            if (surfaceReady) {
                nativeSetString(3, statusToast);
                if (glView != null) glView.requestRender();
            }
            mainHandler.postDelayed(clearToastRunnable, STATUS_TOAST_MS);
        }
    }

    private void pushState() {
        if (!surfaceReady) return;
        if (bluetoothBridge != null) {
            btState = bluetoothBridge.getBtState();
            isPlaying = bluetoothBridge.isPlaying();
            btDevice = bluetoothBridge.getBtDevice();
            trackTitle = bluetoothBridge.getTrackTitle();
            trackArtist = bluetoothBridge.getTrackArtist();
            String bridgeToast = bluetoothBridge.getStatusToast();
            if (bridgeToast != null && !bridgeToast.equals(lastBridgeToast)) {
                lastBridgeToast = bridgeToast;
                if (bridgeToast.length() > 0 && !reverseCameraActive && surfaceReady) {
                    statusToast = bridgeToast;
                    nativeSetString(3, bridgeToast);
                    mainHandler.removeCallbacks(clearToastRunnable);
                    mainHandler.postDelayed(clearToastRunnable, STATUS_TOAST_MS);
                }
            }
            String[] names = bluetoothBridge.getPairedNames();
            pairedCount = names == null ? 0 : Math.min(names.length, BluetoothBridge.MAX_PAIRED);
            activePairedIdx = bluetoothBridge.getActivePairedIdx();
            for (int i = 0; i < BluetoothBridge.MAX_PAIRED; i++) {
                String slotName = (names != null && i < names.length && names[i] != null) ? names[i] : "";
                nativeSetString(5 + i, slotName);
            }
            String[] macs = bluetoothBridge.getPairedMacs();
            for (int i = 0; i < BluetoothBridge.MAX_PAIRED; i++) {
                String slotMac = (macs != null && i < macs.length && macs[i] != null) ? macs[i] : "";
                nativeSetString(16 + i, slotMac);
            }
            nativeSetString(20, bluetoothBridge.getDiscoveredDevicesText());
            nativeSetString(21, bluetoothBridge.getBtDeviceName());
            nativeSetString(22, bluetoothBridge.getBtPin());
            nativeSetString(23, bluetoothBridge.getPreferredMac());
            boolean mock = bluetoothBridge.isMockMode();
            nativeSetBt(
                    bluetoothBridge.isBtEnabled() ? 1 : 0,
                    bluetoothBridge.isAutoAnswer() ? 1 : 0,
                    bluetoothBridge.isScanning() ? 1 : 0,
                    (bluetoothBridge.isSerialAvailable() || mock) ? 1 : 0,
                    (bluetoothBridge.isFeatureAvailable() || mock) ? 1 : 0,
                    (bluetoothBridge.isAdapterAvailable() || mock) ? 1 : 0,
                    (bluetoothBridge.isServiceAvailable() || mock) ? 1 : 0);
            nativeSetString(4, bluetoothBridge.getCallCaller());
            int cs = bluetoothBridge.getCallState();
            int ce = bluetoothBridge.getCallElapsedSec();
            int cm = bluetoothBridge.isCallMuted() ? 1 : 0;
            if (hardwareControl != null) {
                hardwareControl.setCallActive(cs != BluetoothBridge.CALL_NONE);
            }
            nativeSetCall(cs, ce, cm);
            nativeSetCallRoute(bluetoothBridge.isCallAudioOnPhone() ? 1 : 0);
            lastCallState = cs;
            lastCallElapsed = ce;
            lastCallMuted = cm;
            int te = bluetoothBridge.getTrackElapsedSec();
            int td = bluetoothBridge.getTrackDurationSec();
            nativeSetPlaybackPos(te, td);
            lastTrackElapsed = te;
            lastTrackDuration = td;
        }
        if (carPlayWatchdog != null) {
            carplayState = carPlayWatchdog.getState();
        }
        if (wifiBridge != null) {
            nativeSetString(9, wifiBridge.getSsid());
            String[] ssids = wifiBridge.getScanSsids();
            for (int i = 0; i < WifiBridge.MAX_NETWORKS; i++) {
                String slotSsid = (ssids != null && i < ssids.length && ssids[i] != null) ? ssids[i] : "";
                nativeSetString(10 + i, slotSsid);
            }
            nativeSetString(14, wifiBridge.getDetails());
            nativeSetString(15, wifiBridge.getSavedNetworks());
            nativeSetWifiExtra(
                    wifiBridge.getSecuredMask(),
                    wifiBridge.getScanDbm(0), wifiBridge.getScanDbm(1),
                    wifiBridge.getScanDbm(2), wifiBridge.getScanDbm(3),
                    wifiBridge.getScanSignal(0), wifiBridge.getScanSignal(1),
                    wifiBridge.getScanSignal(2), wifiBridge.getScanSignal(3));
            nativeSetWifi(
                    wifiBridge.isEnabled() ? 1 : 0,
                    wifiBridge.isConnected() ? 1 : 0,
                    wifiBridge.getSignalLevel(),
                    wifiBridge.getScanCount(),
                    wifiBridge.getSavedMask(),
                    wifiBridge.getConnectedIdx());
        }
        nativeSetState(btState, carplayState, isPlaying ? 1 : 0,
                pairedCount, activePairedIdx,
                btDevice, trackTitle, trackArtist, "");
        boolean wirelessCarPlay = carPlayWatchdog != null && !carPlayWatchdog.isUsbCarPlay();
        nativeSetCarPlayMode(wirelessCarPlay ? 1 : 0);
        if (glView != null) {
            glView.requestRender();
        }
        if (activityResumed && bluetoothBridge != null) {
            boolean active = (lastCallState == BluetoothBridge.CALL_ACTIVE)
                    || (isPlaying && lastTrackDuration > 0 && lastTrackElapsed < lastTrackDuration);
            mainHandler.removeCallbacks(clockTicker);
            mainHandler.postDelayed(clockTicker, active ? 1000L : 5000L);
        }
    }

    private void mediaNext() {
        if (bluetoothBridge != null && bluetoothBridge.isConnected()) {
            bluetoothBridge.nextTrack();
        } else {
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT);
        }
    }

    private void mediaPrevious() {
        if (bluetoothBridge != null && bluetoothBridge.isConnected()) {
            bluetoothBridge.previousTrack();
        } else {
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS);
        }
    }

    private void mediaPlayPause() {
        if (bluetoothBridge != null && bluetoothBridge.isConnected()) {
            bluetoothBridge.playPause();
        } else {
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
        }
    }

    private void mediaPlay() {
        if (bluetoothBridge != null && bluetoothBridge.isConnected()) {
            bluetoothBridge.play();
        } else {
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY);
        }
    }

    private void mediaPause() {
        if (bluetoothBridge != null && bluetoothBridge.isConnected()) {
            bluetoothBridge.pause();
        } else {
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE);
        }
    }

    private void dispatchMediaKey(int keyCode) {
        AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (am == null) return;
        am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, keyCode));
        am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, keyCode));
    }

    @Override
    protected void onResume() {
        super.onResume();
        activityResumed = true;
        hideSystemUI();
        lastFrameNs = 0;
        glView.onResume();
        mainHandler.removeCallbacks(clockTicker);
        mainHandler.post(clockTicker);
        if (healthBridge != null) healthBridge.onResume();
        if (obdBridge != null) obdBridge.setForeground(true);
        if (gpsMonitor != null && gpsMonitor.hasLocationPermission()) {
            gpsMonitor.start();
        }
        if (appManagerBridge != null) {
            appManagerBridge.onResume();
        }
        if (mediaSessionBridge != null) {
            mediaSessionBridge.refresh();
        }
        if (surfaceReady) {
            pushNotifications();
            pushMediaSessionState();
        }
        syncReturnPillOverlay();
        if (!startupLocationRequested && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && !hasFineLocationPermission()) {
            startupLocationRequested = true;
            requestFineLocationPermission();
        }
    }

    @Override
    protected void onPause() {
        activityResumed = false;
        mainHandler.removeCallbacks(clockTicker);
        if (healthBridge != null) healthBridge.onPause();
        if (obdBridge != null) obdBridge.setForeground(false);
        glView.onPause();
        syncReturnPillOverlay();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        surfaceReady = false;
        btResumePending = false;
        btResumeScheduled = false;
        mainHandler.removeCallbacks(btResumeRunnable);
        mainHandler.removeCallbacks(clockTicker);
        mainHandler.removeCallbacks(clearToastRunnable);
        NotificationBridge.setChangeListener(null);
        try {
            unregisterReceiver(timeChangeReceiver);
        } catch (Exception ignored) {
        }
        if (healthBridge != null) healthBridge.release();
        if (obdBridge != null) obdBridge.release();
        if (bluetoothBridge != null) bluetoothBridge.release();
        if (carPlayWatchdog != null) carPlayWatchdog.release();
        if (hardwareControl != null) hardwareControl.release();
        if (gpsMonitor != null) gpsMonitor.release();
        if (wifiBridge != null) wifiBridge.stop();
        if (filesBridge != null) filesBridge.stop();
        if (appManagerBridge != null) appManagerBridge.stop();
        if (mediaSessionBridge != null) mediaSessionBridge.stop();
        OverlayService.hide(this);
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemUI();
    }

    private void hideSystemUI() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    private void handleAction(int code) {
        try {
            if (code == 1) {
                launchComponent("com.zjinnova.zlink",
                        "com.zjinnova.android.zlink.features.main.MainActivity",
                        "CarPlay");
            } else if (code == 2) {
                if (hardwareControl != null) hardwareControl.launchVideoApp();
            } else if (code == 3) {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            } else if (code == 4) {
                mediaPrevious();
            } else if (code == 5) {
                mediaPlayPause();
            } else if (code == 6) {
                mediaNext();
            } else if (code == 7) {
                if (mediaSessionBridge == null || !mediaSessionBridge.prev()) {
                    mediaPrevious();
                }
            } else if (code == 8) {
                if (mediaSessionBridge == null || !mediaSessionBridge.playPause()) {
                    mediaPlayPause();
                }
            } else if (code == 9) {
                if (mediaSessionBridge == null || !mediaSessionBridge.next()) {
                    mediaNext();
                }
            } else if (code == 50) {
                if (hardwareControl != null) hardwareControl.toggleMute();
            } else if (code >= 10 && code <= 12) {
                if (bluetoothBridge == null) return;
                if (code == 10) bluetoothBridge.enterPairMode();
                else if (code == 11) bluetoothBridge.reconnect();
                else bluetoothBridge.disconnect();
            } else if (code >= 20 && code <= 23) {
                if (bluetoothBridge != null) bluetoothBridge.connectDevice(code - 20);
            } else if (code >= 30 && code <= 33) {
                if (bluetoothBridge != null) bluetoothBridge.forgetDevice(code - 30);
            } else if (code >= 40 && code <= 42) {
                if (carPlayWatchdog == null) return;
                if (code == 40) carPlayWatchdog.restartCarPlay();
                else if (code == 41) carPlayWatchdog.restartBluetooth();
                else carPlayWatchdog.rebootUnit();
            } else if (code == 43) {
                if (hardwareControl != null) hardwareControl.shutDownUnit();
            } else if (code >= 1000 && code <= 1100) {
                if (hardwareControl != null) hardwareControl.setVolume((code - 1000) / 100.0f);
            } else if (code >= 2000 && code <= 2100) {
                if (hardwareControl != null) hardwareControl.setBrightness((code - 2000) / 100.0f);
            } else if (code >= 3000 && code < 3300) {
                if (hardwareControl != null) {
                    int band = (code - 3000) / 100;
                    int db = ((code - 3000) % 100) - 12;
                    hardwareControl.setEqBand(band, db);
                }
            } else if (code >= 3400 && code <= 3408) {
                if (hardwareControl != null) hardwareControl.setEqPreset(code - 3400);
            } else if (code == 3500 || code == 3501) {
                if (hardwareControl != null) hardwareControl.setLoudness(code == 3501);
            } else if (code >= 3600 && code < 3900) {
                if (hardwareControl != null) {
                    int packed = code - 3600;
                    int bal = (packed / 20) - 7;
                    int fad = (packed % 20) - 7;
                    hardwareControl.setSoundStage(bal, fad);
                }
            } else if (code >= 4000 && code < 4800) {
                if (hardwareControl != null) {
                    int ch = (code - 4000) / 200;
                    int pct = (code - 4000) % 200;
                    hardwareControl.setChannelVolume(ch, pct / 100.0f);
                }
            } else if (code >= 5000 && code <= 5100) {
                if (hardwareControl != null) hardwareControl.setDayBrightness((code - 5000) / 100.0f);
            } else if (code >= 5200 && code <= 5300) {
                if (hardwareControl != null) hardwareControl.setNightBrightness((code - 5200) / 100.0f);
            } else if (code == 5400 || code == 5401) {
                if (hardwareControl != null) hardwareControl.setHeadlightAutoDim(code == 5401);
            } else if (code >= 5500 && code <= 5600) {
                if (hardwareControl != null) hardwareControl.setPictureParams(code - 5500, hardwareControl.getSaturationPct());
            } else if (code >= 5700 && code <= 5800) {
                if (hardwareControl != null) hardwareControl.setPictureParams(hardwareControl.getContrastPct(), code - 5700);
            } else if (code >= 5850 && code <= 5852) {
                if (hardwareControl != null) hardwareControl.setPicturePreset(code - 5850);
            } else if (code == 5900 || code == 5901) {
                if (hardwareControl != null) hardwareControl.setScreenOff(code == 5901);
            } else if (code == 5950 || code == 5951) {
                if (hardwareControl != null) hardwareControl.setNightDim(code == 5951);
            } else if (code >= 5960 && code <= 5962) {
                if (hardwareControl != null) hardwareControl.setVolumeHudPos(code - 5960);
            } else if (code == 6000 || code == 6001) {
                if (hardwareControl != null) hardwareControl.setAllowDrivingVideo(code == 6001);
            } else if (code == 6100 || code == 6101) {
                if (hardwareControl != null) hardwareControl.setTouchKeyBeep(code == 6101);
            } else if (code == 6200 || code == 6201) {
                if (hardwareControl != null) hardwareControl.setQuickWake(code == 6201);
            } else if (code >= 6300 && code <= 6302) {
                if (hardwareControl != null) hardwareControl.setReverseAudioMode(code - 6300);
            } else if (code == 6400 || code == 6401) {
                if (hardwareControl != null) hardwareControl.setReverseAutoSwitch(code == 6401);
            } else if (code == 6500 || code == 6501) {
                if (hardwareControl != null) hardwareControl.setReverseMirror(code == 6501);
            } else if (code == 6600 || code == 6601) {
                boolean enabled = code == 6601;
                if (hardwareControl != null) hardwareControl.setAutoLaunchCarPlay(enabled);
                if (carPlayWatchdog != null) carPlayWatchdog.setAutoLaunchCarPlay(enabled);
            } else if (code == 6700 || code == 6701) {
                boolean enabled = code == 6701;
                if (hardwareControl != null) hardwareControl.setAutoReconnect(enabled);
                if (bluetoothBridge != null) bluetoothBridge.setAutoReconnect(enabled);
            } else if (code == 6800 || code == 6801) {
                if (hardwareControl != null) hardwareControl.setClock24h(code == 6801);
            } else if (code == 6810 || code == 6811) {
                if (hardwareControl != null) hardwareControl.setImperialUnits(code == 6811);
            } else if (code == 6820 || code == 6821) {
                if (hardwareControl != null) hardwareControl.setTemperatureFahrenheit(code == 6821);
            } else if (code == 6830 || code == 6831) {
                if (hardwareControl != null) hardwareControl.setAutoTime(code == 6831);
                pushClock();
                if (pushClockInfo() && glView != null) glView.requestRender();
            } else if (code == 6840 || code == 6841) {
                if (hardwareControl != null) hardwareControl.setAutoTimezone(code == 6841);
                pushClock();
                if (pushClockInfo() && glView != null) glView.requestRender();
            } else if (code == 6850 || code == 6851) {
                if (hardwareControl != null) hardwareControl.setGpsRtcSync(code == 6851);
            } else if (code >= 6900 && code <= 6902) {
                if (hardwareControl != null) hardwareControl.setAutoNightMode(code - 6900);
            } else if (code >= 6910 && code <= 6912) {
                if (hardwareControl != null) hardwareControl.setNightTintMode(code - 6910);
            } else if (code == 6920 || code == 6921) {
                if (hardwareControl != null) hardwareControl.setNightTintAuto(code == 6921);
            } else if (code >= 6930 && code <= 6933) {
                if (hardwareControl != null) hardwareControl.setScvLevel(code - 6930);
            } else if (code == 6940 || code == 6941) {
                if (hardwareControl != null) hardwareControl.setBtAutoResume(code == 6941);
            } else if (code >= 6950 && code <= 6954) {
                if (hardwareControl != null) hardwareControl.setSpeedAlertIndex(code - 6950);
            } else if (code == 6970 || code == 6971) {
                if (hardwareControl != null) hardwareControl.setMotionLockEnabled(code == 6971);
            } else if (code == 6980 || code == 6981) {
                boolean enabled = code == 6981;
                if (hardwareControl != null) hardwareControl.setReturnPillEnabled(enabled);
                if (!enabled) {
                    syncReturnPillOverlay();
                } else {
                    boolean permitted = OverlayService.hasOverlayPermission(this);
                    if (!permitted) {
                        showStatusToast("Overlay permission required");
                        try {
                            Intent overlayIntent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION);
                            overlayIntent.setData(Uri.parse("package:" + getPackageName()));
                            overlayIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            startActivity(overlayIntent);
                        } catch (Exception e) {
                            Log.w(TAG, "Unable to open overlay settings: " + e.getMessage());
                        }
                    }
                    syncReturnPillOverlay();
                }
            } else if (code == 7001) {
                if (bluetoothBridge != null) bluetoothBridge.answerCall();
            } else if (code == 7002) {
                if (bluetoothBridge != null) bluetoothBridge.hangUpCall();
            } else if (code == 7003) {
                if (bluetoothBridge != null) bluetoothBridge.toggleCallMute();
            } else if (code == 7020) {
                if (bluetoothBridge != null) bluetoothBridge.setPower(true);
            } else if (code == 7021) {
                if (bluetoothBridge != null) bluetoothBridge.setPower(false);
            } else if (code == 7022) {
                if (bluetoothBridge != null) bluetoothBridge.toggleAutoAnswer();
            } else if (code == 7023) {
                if (bluetoothBridge != null) bluetoothBridge.resetModule();
            } else if (code == 7024) {
                if (bluetoothBridge != null) bluetoothBridge.toggleAudioRoute();
            } else if (code == 7025) {
                if (bluetoothBridge != null) bluetoothBridge.redial();
            } else if (code == 7026) {
                if (bluetoothBridge != null) bluetoothBridge.startScan();
            } else if (code == 7027) {
                if (bluetoothBridge != null) bluetoothBridge.stopScan();
            } else if (code == 7100) {
                if (wifiBridge != null) wifiBridge.setWifiEnabled(false);
            } else if (code == 7101) {
                if (wifiBridge != null) wifiBridge.setWifiEnabled(true);
            } else if (code == 7102) {
                if (!hasFineLocationPermission() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    requestFineLocationPermission();
                } else if (wifiBridge != null) {
                    wifiBridge.triggerScan();
                }
            } else if (code >= 7110 && code <= 7113) {
                if (wifiBridge != null) wifiBridge.connectNetwork(code - 7110);
            } else if (code >= 7200 && code <= 7205) {
                ensureStoragePermissionAndOpenRoot(code - 7200);
            } else if (code == 7210) {
                if (filesBridge != null) filesBridge.navigateUp();
            } else if (code >= 7220 && code <= 7299) {
                if (filesBridge != null) filesBridge.openEntry(code - 7220);
            } else if (code >= 7300 && code <= 7302) {
                if (filesBridge != null) filesBridge.copySelected(code - 7300);
            } else if (code == 7310) {
                if (filesBridge != null) filesBridge.deleteSelected();
            } else if (code == FilesBridge.ACTION_FILES_EJECT_USB) {
                if (filesBridge != null) filesBridge.ejectUsb();
            } else if (code >= 7320 && code <= 7399) {
                if (filesBridge != null) filesBridge.setPage(code - 7320);
            } else if (code == 7401) {
                if (!tryLaunchFirstAvailable(NEWPIPE_PACKAGES, null)) {
                    if (hardwareControl == null || !hardwareControl.launchVideoApp()) {
                        showStatusToast("NewPipe not installed");
                    }
                }
            } else if (code == 7402) {
                launchFirstAvailable(MAPS_PACKAGES, Intent.CATEGORY_APP_MAPS, "Maps");
            } else if (code == 7403) {
                launchFirstAvailable(MUSIC_PACKAGES, Intent.CATEGORY_APP_MUSIC, "Music");
            } else if (code == 7404) {
                launchFirstAvailable(GALLERY_PACKAGES, Intent.CATEGORY_APP_GALLERY, "Gallery");
            } else if (code == 7405) {
                launchFirstAvailable(CALENDAR_PACKAGES, Intent.CATEGORY_APP_CALENDAR, "Calendar");
            } else if (code == 7406) {
                launchFirstAvailable(CLOCK_PACKAGES, AlarmClock.ACTION_SHOW_ALARMS, "Clock");
            } else if (code == 7407) {
                launchFirstAvailable(TERMINAL_PACKAGES, null, "Terminal");
            } else if (code == AppManagerBridge.ACTION_REPAIR_DEFAULT_HOME) {
                if (appManagerBridge != null) appManagerBridge.repairDefaultHome();
            } else if (code == 7411) {
                NotificationBridge.openAccessSettings(this);
            } else if (code == 7412) {
                NotificationBridge.clearAllClearable();
                pushNotifications();
                if (glView != null) glView.requestRender();
            } else if (code == 7501) {
                if (gpsMonitor != null) gpsMonitor.resetTrip();
                if (hardwareControl != null) hardwareControl.clearSavedActiveTrip();
            } else if (code == 7502) {
                if (gpsMonitor != null && !gpsMonitor.hasLocationPermission()) {
                    requestFineLocationPermission();
                } else if (gpsMonitor != null) {
                    if (hasFineLocationPermission() && !gpsMonitor.isGpsProviderEnabled()) {
                        showStatusToast("Enable Location in Android settings");
                        try {
                            Intent locationIntent = new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS);
                            locationIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            startActivity(locationIntent);
                        } catch (Exception e) {
                            Log.w(TAG, "Unable to open Location settings: " + e.getMessage());
                        }
                    }
                    gpsMonitor.start();
                }
            } else if (code == 7503) {
                if (hardwareControl != null) hardwareControl.playSpeedAlertBeep();
            } else if (code == 7530) {
                if (hardwareControl != null) hardwareControl.markParkedNow(gpsMonitor);
            } else if (code == 7531) {
                if (hardwareControl != null) hardwareControl.clearParked();
            } else if (code == 7532) {
                if (hardwareControl != null) hardwareControl.archiveCurrentTripAndReset(gpsMonitor);
            } else if (code == 7533) {
                if (hardwareControl != null) hardwareControl.clearTripHistory();
            } else if (code >= 7550 && code <= 7564) {
                if (hardwareControl != null) hardwareControl.deleteTripAtIndex(code - 7550);
            } else if (code >= 7600 && code <= 7700) {
                if (hardwareControl != null) hardwareControl.applyScvVolume(code - 7600);
            } else if (code >= 7790 && code <= 7795) {
                if (code == 7790) {
                    if (hardwareControl != null) hardwareControl.toggleCameraPeek();
                } else if (code == 7791) {
                    if (obdBridge != null) obdBridge.connect();
                } else if (code == 7792) {
                    if (obdBridge != null) obdBridge.disconnect();
                } else if (code == 7793) {
                    if (obdBridge != null) obdBridge.readDtcs();
                } else if (code == 7794) {
                    if (obdBridge != null) obdBridge.clearDtcs();
                } else if (code == 7795) {
                    if (bluetoothBridge != null) bluetoothBridge.voiceDial();
                }
            } else if (code >= 7800 && code <= 7804) {
                int src = code - 7800;
                if (hardwareControl != null) hardwareControl.setAudioSource(src);
                if (surfaceReady) nativeSetString(38, String.valueOf(src));
            } else if (code == SystemHealthBridge.ACTION_EXPORT_DIAGNOSTICS
                    || code == SystemHealthBridge.ACTION_BACKUP_SETTINGS
                    || code == SystemHealthBridge.ACTION_RESTORE_SETTINGS) {
                handleStorageHealthAction(code);
            } else if (code == SystemHealthBridge.ACTION_ADB_WIFI_TOGGLE) {
                if (healthBridge != null) healthBridge.toggleAdbWifi();
            } else if (code == SystemHealthBridge.ACTION_APPLY_ZRAM) {
                if (healthBridge != null) healthBridge.applyZramNow();
            } else if (code == SystemHealthBridge.ACTION_AUTO_ZRAM_BASE
                    || code == SystemHealthBridge.ACTION_AUTO_ZRAM_BASE + 1) {
                boolean enabled = code == SystemHealthBridge.ACTION_AUTO_ZRAM_BASE + 1;
                if (hardwareControl != null) hardwareControl.setAutoZramEnabled(enabled);
                if (enabled && healthBridge != null) healthBridge.applyZramNow();
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to handle action " + code, e);
        }
    }

    private void handleStorageHealthAction(int code) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            pendingHealthAction = code;
            requestPermissions(new String[]{
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
            }, REQ_STORAGE_PERM);
            return;
        }
        runHealthAction(code);
    }

    private void runHealthAction(int code) {
        if (healthBridge == null) return;
        if (code == SystemHealthBridge.ACTION_EXPORT_DIAGNOSTICS) {
            healthBridge.exportDiagnostics();
        } else if (code == SystemHealthBridge.ACTION_BACKUP_SETTINGS) {
            healthBridge.backupSettings();
        } else if (code == SystemHealthBridge.ACTION_RESTORE_SETTINGS) {
            healthBridge.restoreSettings();
        }
    }

    private void ensureStoragePermissionAndOpenRoot(int rootId) {
        if (filesBridge == null) return;
        boolean hasRead = checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
        boolean hasWrite = checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
        if (hasRead && hasWrite) {
            filesBridge.openRoot(rootId);
            return;
        }
        pendingFilesRootId = rootId;
        boolean needLocation = !hasFineLocationPermission()
                && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M;
        if (needLocation) {
            requestPermissions(new String[]{
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
            }, REQ_STORAGE_PERM);
        } else {
            requestPermissions(new String[]{
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
            }, REQ_STORAGE_PERM);
        }
        filesBridge.openRoot(rootId);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        boolean locationGranted = hasFineLocationPermission()
                || permissionGranted(permissions, grantResults, Manifest.permission.ACCESS_FINE_LOCATION);
        if (locationGranted) {
            if (gpsMonitor != null) gpsMonitor.start();
            if (wifiBridge != null) wifiBridge.triggerScan();
        } else if (requestCode == REQ_LOCATION_PERM) {
            showStatusToast("Location permission denied");
            return;
        }
        if (requestCode != REQ_STORAGE_PERM) return;
        boolean storageGranted = permissionGranted(permissions, grantResults,
                Manifest.permission.READ_EXTERNAL_STORAGE);
        if (!storageGranted) {
            showStatusToast("Storage permission denied");
        }
        if (pendingHealthAction >= 0) {
            int pending = pendingHealthAction;
            pendingHealthAction = -1;
            if (storageGranted) {
                runHealthAction(pending);
            }
            return;
        }
        int rootId = pendingFilesRootId >= 0 ? pendingFilesRootId : FilesBridge.ROOT_INTERNAL;
        pendingFilesRootId = -1;
        if (filesBridge != null) {
            filesBridge.openRoot(rootId);
        }
    }

    private boolean permissionGranted(String[] permissions, int[] grantResults, String permission) {
        if (permissions == null || grantResults == null) return false;
        for (int i = 0; i < permissions.length && i < grantResults.length; i++) {
            if (permission.equals(permissions[i])) {
                return grantResults[i] == PackageManager.PERMISSION_GRANTED;
            }
        }
        return false;
    }

    private void launchComponent(String pkg, String cls, String label) {
        try {
            Intent intent = new Intent();
            intent.setComponent(new ComponentName(pkg, cls));
            startActivity(intent);
        } catch (ActivityNotFoundException e) {
            launchPackage(pkg, label);
        }
    }

    private boolean launchFirstAvailable(String[] packages, String categoryOrAction, String label) {
        if (tryLaunchFirstAvailable(packages, categoryOrAction)) {
            return true;
        }
        Log.w(TAG, label + " not installed");
        showStatusToast(label + " not installed");
        return false;
    }

    private boolean tryLaunchFirstAvailable(String[] packages, String categoryOrAction) {
        PackageManager pm = getPackageManager();
        if (packages != null) {
            for (String pkg : packages) {
                try {
                    Intent intent = pm.getLaunchIntentForPackage(pkg);
                    if (intent == null) continue;
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(intent);
                    return true;
                } catch (Exception e) {
                    Log.w(TAG, "Unable to launch " + pkg + ": " + e.getMessage());
                }
            }
        }
        if (categoryOrAction != null && categoryOrAction.length() > 0) {
            try {
                Intent intent;
                if (categoryOrAction.startsWith("android.intent.category.")) {
                    intent = Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, categoryOrAction);
                } else {
                    intent = new Intent(categoryOrAction);
                }
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                if (intent.resolveActivity(pm) != null) {
                    startActivity(intent);
                    return true;
                }
            } catch (Exception e) {
                Log.w(TAG, "Unable to launch " + categoryOrAction + ": " + e.getMessage());
            }
        }
        return false;
    }

    private void launchPackage(String pkg, String label) {
        Intent intent = getPackageManager().getLaunchIntentForPackage(pkg);
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } else {
            Log.w(TAG, label + " not installed (" + pkg + ")");
            showStatusToast(label + " not installed");
        }
    }

    private Typeface loadAssetTypeface(String assetPath, String fallbackFamily, int fallbackStyle) {
        try {
            return Typeface.createFromAsset(getAssets(), assetPath);
        } catch (Exception e) {
            Log.w(TAG, "Asset font missing (" + assetPath + "), falling back to " + fallbackFamily);
            return Typeface.create(fallbackFamily, fallbackStyle);
        }
    }

    private static int glyphCodePoint(int index) {
        if (index < 95) return 32 + index;
        int extra = index - 95;
        return extra < EXTRA_CODEPOINTS.length ? EXTRA_CODEPOINTS[extra] : 32;
    }

    private FontAtlas bakeFontAtlas(Typeface tf, int scale) {
        int fw = FONT_W * scale;
        int fh = FONT_H * scale;
        int cell = FONT_CELL * scale;
        float rasterPx = FONT_RASTER_PX * scale;
        float padX = 4f * scale;
        float baselineY = 50f * scale;

        Bitmap bitmap = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);

        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        paint.setTypeface(tf);
        paint.setColor(0xFFFFFFFF);
        paint.setTextSize(rasterPx);
        paint.setTextAlign(Paint.Align.LEFT);

        Paint.FontMetrics fm = paint.getFontMetrics();
        FontAtlas fa = new FontAtlas();
        fa.w = fw;
        fa.h = fh;
        fa.ascent = fm.ascent < 0f ? (-fm.ascent / rasterPx) : 0.92f;
        fa.descent = fm.descent > 0f ? (fm.descent / rasterPx) : 0.24f;
        fa.leading = fm.leading > 0f ? (fm.leading / rasterPx) : 0.0f;

        Rect capBounds = new Rect();
        paint.getTextBounds("H", 0, 1, capBounds);
        fa.capHeight = capBounds.height() > 0 ? (capBounds.height() / rasterPx) : 0.727f;

        fa.advances = new float[GLYPH_COUNT];
        for (int i = 0; i < GLYPH_COUNT; i++) {
            String glyph = new String(Character.toChars(glyphCodePoint(i)));
            fa.advances[i] = paint.measureText(glyph) / rasterPx;
            int col = i % FONT_COLS;
            int row = i / FONT_COLS;
            canvas.drawText(glyph, col * cell + padX, row * cell + baselineY, paint);
        }

        int[] rowBuf = new int[fw];
        fa.pixels = new byte[fw * fh];
        for (int y = 0; y < fh; y++) {
            bitmap.getPixels(rowBuf, 0, fw, 0, y, fw, 1);
            int dstOff = y * fw;
            for (int x = 0; x < fw; x++) {
                fa.pixels[dstOff + x] = (byte) ((rowBuf[x] >>> 24) & 0xFF);
            }
        }
        bitmap.recycle();
        return fa;
    }

    private void buildFontAtlases() {
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        int minDim = Math.min(dm.widthPixels, dm.heightPixels);
        int atlasScale = (minDim >= 900) ? 2 : 1;
        Typeface interMed = loadAssetTypeface("fonts/Inter-Medium.ttf", "sans-serif-medium", Typeface.NORMAL);
        Typeface interSemi = loadAssetTypeface("fonts/Inter-SemiBold.ttf", "sans-serif", Typeface.BOLD);
        Typeface jbMono = loadAssetTypeface("fonts/JetBrainsMono-Medium.ttf", "monospace", Typeface.NORMAL);
        fontAtlases[0] = bakeFontAtlas(interMed, atlasScale);
        fontAtlases[1] = bakeFontAtlas(interSemi, atlasScale);
        fontAtlases[2] = bakeFontAtlas(jbMono, atlasScale);
    }

    private void buildIconAtlas() {
        Bitmap bitmap = Bitmap.createBitmap(ICON_W, ICON_H, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);

        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(0xFFFFFFFF);

        Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(4.5f);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        stroke.setColor(0xFFFFFFFF);

        Paint clear = new Paint(Paint.ANTI_ALIAS_FLAG);
        clear.setStyle(Paint.Style.FILL);
        clear.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.CLEAR));

        for (int id = 1; id <= ICON_COUNT; id++) {
            int col = (id - 1) % ICON_COLS;
            int row = (id - 1) / ICON_COLS;
            canvas.save();
            canvas.translate(col * ICON_CELL, row * ICON_CELL);
            drawIcon(canvas, id, fill, stroke, clear);
            canvas.restore();
        }

        int[] pixels = new int[ICON_W * ICON_H];
        bitmap.getPixels(pixels, 0, ICON_W, 0, 0, ICON_W, ICON_H);
        iconPixels = new byte[ICON_W * ICON_H];
        for (int i = 0; i < pixels.length; i++) {
            iconPixels[i] = (byte) ((pixels[i] >>> 24) & 0xFF);
        }
        bitmap.recycle();
    }

    // Matches lookup_icon_id() order in android/jni/host.c (1..16).
    private static void drawIcon(Canvas c, int id, Paint fill, Paint stroke, Paint clear) {
        Path p;
        switch (id) {
            case 1: // wifi
                c.drawCircle(32f, 49f, 3.8f, fill);
                for (int r : new int[]{13, 23, 33}) {
                    c.drawArc(new RectF(32f - r, 49f - r, 32f + r, 49f + r),
                            225f, 90f, false, stroke);
                }
                break;

            case 2: // bluetooth
                p = new Path();
                p.moveTo(31f, 10f);
                p.lineTo(31f, 54f);
                p.moveTo(31f, 10f);
                p.lineTo(44f, 22f);
                p.lineTo(20f, 43f);
                p.moveTo(31f, 54f);
                p.lineTo(44f, 42f);
                p.lineTo(20f, 21f);
                c.drawPath(p, stroke);
                break;

            case 3: // moon
                c.drawCircle(33f, 33f, 18f, fill);
                c.drawCircle(42f, 25f, 15f, clear);
                break;

            case 4: // square.grid.2x2 (apps 3x3 or 2x2)
                for (int gy = 0; gy < 3; gy++) {
                    for (int gx = 0; gx < 3; gx++) {
                        float x = 13f + gx * 14f;
                        float y = 13f + gy * 14f;
                        c.drawRoundRect(new RectF(x, y, x + 9f, y + 9f), 2.5f, 2.5f, fill);
                    }
                }
                break;

            case 5: // gearshape
                c.drawCircle(32f, 32f, 15f, stroke);
                c.drawCircle(32f, 32f, 6f, stroke);
                for (int k = 0; k < 8; k++) {
                    double a = k * Math.PI / 4.0;
                    float cos = (float) Math.cos(a);
                    float sin = (float) Math.sin(a);
                    c.drawLine(32f + cos * 17f, 32f + sin * 17f,
                            32f + cos * 22f, 32f + sin * 22f, stroke);
                }
                break;

            case 6: // power
                c.drawArc(new RectF(14f, 15f, 50f, 51f), -55f, 290f, false, stroke);
                c.drawLine(32f, 11f, 32f, 29f, stroke);
                break;

            case 7: // play.fill
                p = new Path();
                p.moveTo(22f, 13f);
                p.lineTo(22f, 51f);
                p.lineTo(50f, 32f);
                p.close();
                c.drawPath(p, fill);
                break;

            case 8: // pause.fill
                c.drawRoundRect(new RectF(18f, 13f, 28f, 51f), 3f, 3f, fill);
                c.drawRoundRect(new RectF(36f, 13f, 46f, 51f), 3f, 3f, fill);
                break;

            case 9: // backward.end.fill
                c.drawRoundRect(new RectF(14f, 15f, 21f, 49f), 2.5f, 2.5f, fill);
                p = new Path();
                p.moveTo(50f, 14f);
                p.lineTo(50f, 50f);
                p.lineTo(23f, 32f);
                p.close();
                c.drawPath(p, fill);
                break;

            case 10: // forward.end.fill
                c.drawRoundRect(new RectF(43f, 15f, 50f, 49f), 2.5f, 2.5f, fill);
                p = new Path();
                p.moveTo(14f, 14f);
                p.lineTo(14f, 50f);
                p.lineTo(41f, 32f);
                p.close();
                c.drawPath(p, fill);
                break;

            case 11: // speaker.wave.2.fill
                p = new Path();
                p.moveTo(11f, 25f);
                p.lineTo(21f, 25f);
                p.lineTo(34f, 14f);
                p.lineTo(34f, 50f);
                p.lineTo(21f, 39f);
                p.lineTo(11f, 39f);
                p.close();
                c.drawPath(p, fill);
                c.drawArc(new RectF(24f, 21f, 45f, 43f), -42f, 84f, false, stroke);
                c.drawArc(new RectF(16f, 13f, 53f, 51f), -42f, 84f, false, stroke);
                break;

            case 12: // speaker.slash.fill
                p = new Path();
                p.moveTo(11f, 25f);
                p.lineTo(21f, 25f);
                p.lineTo(34f, 14f);
                p.lineTo(34f, 50f);
                p.lineTo(21f, 39f);
                p.lineTo(11f, 39f);
                p.close();
                c.drawPath(p, fill);
                c.drawLine(41f, 23f, 53f, 41f, stroke);
                c.drawLine(53f, 23f, 41f, 41f, stroke);
                break;

            case 13: // arrow.right
                c.drawLine(14f, 32f, 48f, 32f, stroke);
                p = new Path();
                p.moveTo(35f, 19f);
                p.lineTo(49f, 32f);
                p.lineTo(35f, 45f);
                c.drawPath(p, stroke);
                break;

            case 14: // chevron.left
                p = new Path();
                p.moveTo(40f, 14f);
                p.lineTo(22f, 32f);
                p.lineTo(40f, 50f);
                c.drawPath(p, stroke);
                break;

            case 15: // chevron.right
                p = new Path();
                p.moveTo(24f, 14f);
                p.lineTo(42f, 32f);
                p.lineTo(24f, 50f);
                c.drawPath(p, stroke);
                break;

            case 16: // location.north.fill (CarPlay navigation arrow tilted slightly)
                p = new Path();
                p.moveTo(52f, 32f);
                p.lineTo(14f, 15f);
                p.lineTo(23f, 32f);
                p.lineTo(14f, 49f);
                p.close();
                c.drawPath(p, fill);
                break;

            default:
                break;
        }
    }
}
