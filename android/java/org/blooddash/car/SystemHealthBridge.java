package org.blooddash.car;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.StatFs;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Pattern;

/**
 * Thin Android adapter for live device health, ZRAM/OOM setup, ADB-over-Wi-Fi,
 * diagnostics export, and non-secret settings backup/restore.
 * All rendering, thresholds, unit conversion and formatting live in Blood.
 */
public class SystemHealthBridge {
    private static final String TAG = "Vuelta";
    public static final int ACTION_EXPORT_DIAGNOSTICS = 7710;
    public static final int ACTION_BACKUP_SETTINGS = 7711;
    public static final int ACTION_RESTORE_SETTINGS = 7712;
    public static final int ACTION_ADB_WIFI_TOGGLE = 7720;
    public static final int ACTION_APPLY_ZRAM = 7730;
    public static final int ACTION_AUTO_ZRAM_BASE = 7731;
    private static final long SAMPLE_INTERVAL_MS = 5000L;
    private static final String BACKUP_FILENAME = "vuelta-settings.json";
    private static final String DIAG_PREFIX = "vuelta-diag-";
    private static final String DOWNLOAD_SUBDIR = "Vuelta";

    private static final String ADB_PROP = "service.adb.tcp.port";
    private static final String ADB_PORT = "5555";
    private static final long ZRAM_MIN_SWAP_KB = 128L * 1024L;

    private static final String[] SETTING_KEYS = {
            "eq_preset",
            "loudness",
            "eq_bass",
            "eq_mid",
            "eq_treble",
            "balance",
            "fader",
            "vol_media",
            "vol_nav",
            "vol_calls",
            "vol_wake",
            "day_brightness",
            "night_brightness",
            "headlight_auto_dim",
            "picture_preset",
            "contrast",
            "saturation",
            "auto_launch_carplay",
            "allow_driving_video",
            "reverse_audio_mode",
            "reverse_auto_switch",
            "reverse_mirror",
            "quick_wake",
            "touch_key_beep",
            "auto_reconnect",
            "night_dim",
            "volume_hud_pos",
            "clock_24h",
            "unit_imperial",
            "temp_fahrenheit",
            "auto_time",
            "auto_timezone",
            "gps_rtc_sync",
            "auto_night_mode",
            "night_tint_mode",
            "night_tint_auto",
            "scv_level",
            "bt_auto_resume",
            "speed_alert_kmh",
            "motion_lock_enabled",
            "return_pill_enabled",
            "auto_zram_enabled"
    };

    private static final boolean[] SETTING_BOOL = {
            false, true, false, false, false, false, false,
            false, false, false, false,
            false, false, true, false, false, false,
            true, true, false, true, true,
            true, true, true, true, false,
            true, true, true, true, true, true,
            false, false, true,
            false, true,
            false, true,
            true,
            true
    };

    private static final Pattern SENSITIVE_LOG = Pattern.compile(
            "(?i)(password|passwd|passcode|preshared|\\bpwd\\b|\\bpin\\b|\\bpsk\\b|\\btoken\\b|secret|authorization|credential|wpa)");

    public interface Listener {
        void onTelemetry(
                int ramUsedMb, int ramTotalMb, int zramMb,
                int storageFreeTenths, int storageTotalTenths,
                int cpuFreqMhz, int cpuTempC);

        void onHardwareInfo(String device, String androidAbi, String kernel, String appVersion);

        void onWifiIp(String ip);

        void onAdbWifiState(boolean enabled);

        void onStatusMessage(String message);

        void onSettingsRestored(int[] values, String shortcuts, String timezoneOverride, String keymap);
    }

    private static final class Telemetry {
        int ramUsedMb;
        int ramTotalMb;
        int zramMb;
        int storageFreeTenths;
        int storageTotalTenths;
        int cpuFreqMhz;
        int cpuTempC = -1;
    }

    private static final class SaveResult {
        final boolean onUsb;

        SaveResult(boolean onUsb) {
            this.onUsb = onUsb;
        }
    }

    private static final class ParsedBackup {
        final int[] values;
        final String shortcuts;
        final String timezoneOverride;
        final String keymap;

        ParsedBackup(int[] values, String shortcuts, String timezoneOverride, String keymap) {
            this.values = values;
            this.shortcuts = shortcuts;
            this.timezoneOverride = timezoneOverride;
            this.keymap = keymap;
        }
    }

    private final Context context;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final WifiManager wifiManager;
    private final Object sleepLock = new Object();

    private volatile Listener listener;
    private volatile HardwareControl hardwareControl;
    private volatile boolean released = false;
    private volatile boolean samplerRunning = false;
    private volatile int samplerGeneration = 0;
    private Thread samplerThread;
    private boolean bootZramChecked = false;

    private volatile boolean staticLoaded = false;
    private volatile String deviceInfo = "";
    private volatile String androidAbi = "";
    private volatile String kernelInfo = "";
    private volatile String appVersion = "";
    private volatile String wifiIp = "Offline";

    private volatile boolean adbWifiEnabled = false;
    private volatile boolean hasTelemetry = false;
    private volatile int lastRamUsedMb = 0;
    private volatile int lastRamTotalMb = 0;
    private volatile int lastZramMb = 0;
    private volatile int lastStorageFreeTenths = 0;
    private volatile int lastStorageTotalTenths = 0;
    private volatile int lastCpuFreqMhz = 0;
    private volatile int lastCpuTempC = -1;

    public SystemHealthBridge(Context context) {
        this.context = context.getApplicationContext();
        this.wifiManager = (WifiManager) this.context.getSystemService(Context.WIFI_SERVICE);
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void setHardwareControl(HardwareControl hardwareControl) {
        this.hardwareControl = hardwareControl;
    }

    /** Starts foreground sampling and applies boot-time Auto-ZRAM if enabled. */
    public void onResume() {
        if (released) return;
        loadStaticInfoOnce();
        startSampler();
        if (!bootZramChecked) {
            bootZramChecked = true;
            HardwareControl hc = hardwareControl;
            if (hc != null && hc.isAutoZramEnabled()) {
                applyZramInternal(true);
            }
        }
        pushAll();
    }

    /** Stops sampling immediately when the launcher leaves foreground. */
    public void onPause() {
        stopSampler();
    }

    public void release() {
        released = true;
        stopSampler();
        listener = null;
    }

    /** Re-pushes cached health data after the native surface becomes ready. */
    public void pushAll() {
        if (released) return;
        Listener l = listener;
        if (l == null) return;
        if (staticLoaded) {
            l.onHardwareInfo(deviceInfo, androidAbi, kernelInfo, appVersion);
        }
        if (hasTelemetry) {
            l.onTelemetry(
                    lastRamUsedMb, lastRamTotalMb, lastZramMb,
                    lastStorageFreeTenths, lastStorageTotalTenths,
                    lastCpuFreqMhz, lastCpuTempC);
        }
        l.onWifiIp(wifiIp);
        l.onAdbWifiState(adbWifiEnabled);
    }

    private void startSampler() {
        if (samplerRunning || released) return;
        samplerRunning = true;
        final int gen = ++samplerGeneration;
        samplerThread = new Thread(new Runnable() {
            @Override
            public void run() {
                boolean first = true;
                while (samplerRunning && !released && gen == samplerGeneration) {
                    try {
                        if (!staticLoaded) loadStaticInfoOnce();
                        Telemetry t = readTelemetry();
                        final String ip = readWifiIp();
                        lastRamUsedMb = t.ramUsedMb;
                        lastRamTotalMb = t.ramTotalMb;
                        lastZramMb = t.zramMb;
                        lastStorageFreeTenths = t.storageFreeTenths;
                        lastStorageTotalTenths = t.storageTotalTenths;
                        lastCpuFreqMhz = t.cpuFreqMhz;
                        lastCpuTempC = t.cpuTempC;
                        hasTelemetry = true;
                        wifiIp = ip;

                        boolean adbChanged = false;
                        if (first) {
                            String prop = readSystemProperty(ADB_PROP);
                            boolean on = ADB_PORT.equals(prop.trim());
                            if (on != adbWifiEnabled) {
                                adbWifiEnabled = on;
                                adbChanged = true;
                            }
                        }
                        final boolean notifyAdb = adbChanged;
                        post(new Runnable() {
                            @Override
                            public void run() {
                                Listener l = listener;
                                if (l == null) return;
                                l.onTelemetry(
                                        lastRamUsedMb, lastRamTotalMb, lastZramMb,
                                        lastStorageFreeTenths, lastStorageTotalTenths,
                                        lastCpuFreqMhz, lastCpuTempC);
                                l.onWifiIp(ip);
                                if (notifyAdb) l.onAdbWifiState(adbWifiEnabled);
                            }
                        });
                    } catch (Throwable t) {
                        Log.w(TAG, "Health sample failed: " + t.getMessage());
                    }
                    first = false;
                    synchronized (sleepLock) {
                        if (samplerRunning && !released && gen == samplerGeneration) {
                            try {
                                sleepLock.wait(SAMPLE_INTERVAL_MS);
                            } catch (InterruptedException ignored) {
                            }
                        }
                    }
                }
                if (gen == samplerGeneration) samplerRunning = false;
            }
        }, "blood-health-sampler");
        samplerThread.setDaemon(true);
        samplerThread.start();
    }

    private void stopSampler() {
        samplerRunning = false;
        samplerGeneration++;
        synchronized (sleepLock) {
            sleepLock.notifyAll();
        }
        samplerThread = null;
    }

    private void post(Runnable runnable) {
        if (released) return;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (!released) runnable.run();
            }
        });
    }

    private void postStatus(final String message) {
        post(new Runnable() {
            @Override
            public void run() {
                Listener l = listener;
                if (l != null) l.onStatusMessage(message);
            }
        });
    }

    // ---------------------------------------------------------------- static hardware info

    private synchronized void loadStaticInfoOnce() {
        if (staticLoaded) return;
        staticLoaded = true;
        try {
            String model = clean(Build.MODEL);
            String board = clean(Build.BOARD);
            String hardware = clean(Build.HARDWARE);
            List<String> parts = new ArrayList<>();
            addDistinct(parts, model);
            addDistinct(parts, board);
            addDistinct(parts, hardware);
            StringBuilder device = new StringBuilder();
            for (int i = 0; i < parts.size(); i++) {
                if (i > 0) device.append(" · ");
                device.append(parts.get(i));
            }
            deviceInfo = device.length() > 0 ? device.toString() : "Unknown device";
        } catch (Throwable t) {
            deviceInfo = "Unknown device";
        }
        try {
            String abi = "unknown";
            if (Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0
                    && Build.SUPPORTED_ABIS[0] != null) {
                abi = Build.SUPPORTED_ABIS[0];
            }
            androidAbi = "Android " + Build.VERSION.RELEASE + " · API "
                    + Build.VERSION.SDK_INT + " · " + abi;
        } catch (Throwable t) {
            androidAbi = "Android " + Build.VERSION.RELEASE + " · API " + Build.VERSION.SDK_INT;
        }
        try {
            String version = System.getProperty("os.version");
            if (version == null || version.trim().length() == 0) {
                version = readFirstLine("/proc/version");
            }
            version = clean(version);
            if (version.length() == 0) {
                kernelInfo = "Linux kernel";
            } else if (version.toLowerCase(Locale.US).startsWith("linux")) {
                kernelInfo = version;
            } else {
                kernelInfo = "Linux " + version;
            }
        } catch (Throwable t) {
            kernelInfo = "Linux kernel";
        }
        try {
            PackageInfo info = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            appVersion = info.versionName != null ? info.versionName : "unknown";
        } catch (Throwable t) {
            appVersion = "unknown";
        }
        wifiIp = readWifiIp();
    }

    private static void addDistinct(List<String> list, String value) {
        if (value == null) return;
        String v = value.trim();
        if (v.length() == 0) return;
        for (String existing : list) {
            if (existing.equalsIgnoreCase(v)) return;
        }
        list.add(v);
    }

    private static String clean(String value) {
        return value == null ? "" : value.trim();
    }

    // ---------------------------------------------------------------- telemetry readers

    private Telemetry readTelemetry() {
        Telemetry t = new Telemetry();
        long memTotalKb = 0L;
        long memAvailableKb = -1L;
        long memFreeKb = 0L;
        long buffersKb = 0L;
        long cachedKb = 0L;
        long swapTotalKb = 0L;
        long swapFreeKb = 0L;
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream("/proc/meminfo"), "UTF-8"));
            String line;
            while ((line = br.readLine()) != null) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length < 2) continue;
                long kb;
                try {
                    kb = Long.parseLong(parts[1]);
                } catch (NumberFormatException e) {
                    continue;
                }
                String key = parts[0];
                if ("MemTotal:".equals(key)) memTotalKb = kb;
                else if ("MemAvailable:".equals(key)) memAvailableKb = kb;
                else if ("MemFree:".equals(key)) memFreeKb = kb;
                else if ("Buffers:".equals(key)) buffersKb = kb;
                else if ("Cached:".equals(key)) cachedKb = kb;
                else if ("SwapTotal:".equals(key)) swapTotalKb = kb;
                else if ("SwapFree:".equals(key)) swapFreeKb = kb;
            }
        } catch (Throwable ignored) {
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (IOException ignored) {
                }
            }
        }
        if (memAvailableKb < 0L) {
            memAvailableKb = memFreeKb + buffersKb + cachedKb;
        }
        t.ramTotalMb = (int) Math.round(memTotalKb / 1024.0);
        long usedKb = Math.max(0L, memTotalKb - memAvailableKb);
        t.ramUsedMb = (int) Math.round(usedKb / 1024.0);

        long disksize = readLongFile("/sys/block/zram0/disksize");
        if (disksize > 0L) {
            t.zramMb = (int) Math.round(disksize / (1024.0 * 1024.0));
        } else {
            long swapUsed = Math.max(0L, swapTotalKb - swapFreeKb);
            t.zramMb = (int) Math.round((swapTotalKb > 0L ? swapTotalKb : swapUsed) / 1024.0);
        }

        try {
            StatFs stat = new StatFs(Environment.getDataDirectory().getPath());
            long totalBytes = stat.getTotalBytes();
            long availBytes = stat.getAvailableBytes();
            double gib = 1024.0 * 1024.0 * 1024.0;
            t.storageTotalTenths = (int) Math.round(totalBytes / gib * 10.0);
            t.storageFreeTenths = (int) Math.round(availBytes / gib * 10.0);
        } catch (Throwable ignored) {
        }

        try {
            long khz = readLongFile("/sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq");
            if (khz <= 0L) {
                khz = readLongFile("/sys/devices/system/cpu/cpu0/cpufreq/cpuinfo_cur_freq");
            }
            if (khz > 0L) {
                t.cpuFreqMhz = (int) Math.round(khz / 1000.0);
            }
        } catch (Throwable ignored) {
        }

        t.cpuTempC = readThermalC();
        return t;
    }

    private static int readThermalC() {
        for (int i = 0; i < 4; i++) {
            String path = "/sys/class/thermal/thermal_zone" + i + "/temp";
            String raw = readFirstLine(path);
            if (raw.length() == 0) continue;
            try {
                double v = Double.parseDouble(raw.trim());
                if (v > 1000.0) {
                    int c = (int) Math.round(v / 1000.0);
                    if (c >= 0 && c <= 200) return c;
                } else if (v >= 10.0 && v <= 120.0) {
                    int c = (int) Math.round(v);
                    if (c >= 10 && c <= 120) return c;
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return -1;
    }

    private static String readFirstLine(String path) {
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream(path), "UTF-8"));
            String line = br.readLine();
            return line == null ? "" : line.trim();
        } catch (Throwable ignored) {
            return "";
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static long readLongFile(String path) {
        String raw = readFirstLine(path);
        if (raw.length() == 0) return 0L;
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static long readSwapTotalKb() {
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream("/proc/meminfo"), "UTF-8"));
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("SwapTotal:")) {
                    String[] parts = line.trim().split("\\s+");
                    if (parts.length >= 2) {
                        return Long.parseLong(parts[1]);
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (IOException ignored) {
                }
            }
        }
        return 0L;
    }

    private String readWifiIp() {
        try {
            if (wifiManager == null) return "Offline";
            WifiInfo info = wifiManager.getConnectionInfo();
            if (info == null) return "Offline";
            int ip = info.getIpAddress();
            if (ip == 0) return "Offline";
            return (ip & 0xFF) + "." + ((ip >> 8) & 0xFF) + "."
                    + ((ip >> 16) & 0xFF) + "." + ((ip >> 24) & 0xFF);
        } catch (Throwable t) {
            return "Offline";
        }
    }

    private static String readSystemProperty(String name) {
        String out = runCommandCapture(new String[]{"getprop", name}, 600L);
        return out == null ? "" : out.trim();
    }

    // ---------------------------------------------------------------- ZRAM & ADB over Wi-Fi

    public void applyZramNow() {
        applyZramInternal(true);
    }

    private void applyZramInternal(final boolean announce) {
        if (released) return;
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = configureZramBlocking();
                if (announce) {
                    postStatus(ok ? "ZRAM active" : "ZRAM requires root");
                }
            }
        }, "zram-apply");
        thread.setDaemon(true);
        thread.start();
    }

    private boolean configureZramBlocking() {
        boolean swapOk;
        long swapKb = readSwapTotalKb();
        if (swapKb >= ZRAM_MIN_SWAP_KB) {
            swapOk = true;
        } else if (new File("/sys/block/zram0").exists()) {
            HardwareControl.runSuCommand(
                    "swapoff /dev/block/zram0 2>/dev/null; "
                            + "echo 1 > /sys/block/zram0/reset; "
                            + "echo 536870912 > /sys/block/zram0/disksize; "
                            + "mkswap /dev/block/zram0 && swapon /dev/block/zram0");
            swapOk = readSwapTotalKb() >= ZRAM_MIN_SWAP_KB;
        } else {
            swapOk = false;
        }
        HardwareControl.runSuCommand("echo -500 > /proc/" + Process.myPid() + "/oom_score_adj");
        return swapOk;
    }

    public void toggleAdbWifi() {
        if (released) return;
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                String current = readSystemProperty(ADB_PROP);
                boolean wantEnable = !(ADB_PORT.equals(current) || adbWifiEnabled);
                if (wantEnable) {
                    HardwareControl.runSuCommand(
                            "setprop service.adb.tcp.port 5555 && stop adbd && start adbd");
                    String value = readSystemProperty(ADB_PROP);
                    boolean ok = ADB_PORT.equals(value);
                    adbWifiEnabled = ok;
                    final boolean enabled = ok;
                    post(new Runnable() {
                        @Override
                        public void run() {
                            Listener l = listener;
                            if (l != null) l.onAdbWifiState(enabled);
                        }
                    });
                    if (ok) {
                        String ip = readWifiIp();
                        postStatus("ADB over Wi-Fi: " + ip + ":" + ADB_PORT);
                    } else {
                        postStatus("ADB over Wi-Fi requires root");
                    }
                } else {
                    boolean ok = disableAdbWifiBlocking();
                    if (ok) {
                        adbWifiEnabled = false;
                        post(new Runnable() {
                            @Override
                            public void run() {
                                Listener l = listener;
                                if (l != null) l.onAdbWifiState(false);
                            }
                        });
                        postStatus("ADB over Wi-Fi off");
                    } else {
                        postStatus("ADB over Wi-Fi requires root");
                    }
                }
            }
        }, "adb-wifi-toggle");
        thread.setDaemon(true);
        thread.start();
    }

    private boolean disableAdbWifiBlocking() {
        HardwareControl.runSuCommand(
                "setprop service.adb.tcp.port -1 && stop adbd && start adbd");
        String value = readSystemProperty(ADB_PROP);
        return !ADB_PORT.equals(value);
    }

    /** ACC-off security hook: never leave debug ADB port 5555 exposed in a parked/sleeping car. */
    public void disableAdbWifiOnAccOff() {
        if (released) return;
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                String value = readSystemProperty(ADB_PROP);
                boolean propOn = ADB_PORT.equals(value);
                if (!propOn && !adbWifiEnabled) return;
                boolean ok = disableAdbWifiBlocking();
                if (ok) {
                    adbWifiEnabled = false;
                    post(new Runnable() {
                        @Override
                        public void run() {
                            Listener l = listener;
                            if (l != null) l.onAdbWifiState(false);
                        }
                    });
                }
            }
        }, "adb-wifi-acc-off");
        thread.setDaemon(true);
        thread.start();
    }

    // ---------------------------------------------------------------- diagnostics & backup/restore

    public void exportDiagnostics() {
        if (released) return;
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Telemetry t = readTelemetry();
                    String stamp = new SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(new Date());
                    String content = buildDiagnosticsText(t);
                    SaveResult result = writeExportFile(DIAG_PREFIX + stamp + ".txt", content);
                    if (result == null) {
                        postStatus("Diagnostics export failed");
                    } else {
                        postStatus(result.onUsb ? "Diagnostics saved to USB" : "Saved to Downloads/Vuelta");
                    }
                } catch (Throwable e) {
                    Log.w(TAG, "Diagnostics export failed: " + e.getMessage());
                    postStatus("Diagnostics export failed");
                }
            }
        }, "diag-export");
        thread.setDaemon(true);
        thread.start();
    }

    public void backupSettings() {
        if (released) return;
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                HardwareControl hc = hardwareControl;
                if (hc == null) {
                    postStatus("Settings backup failed");
                    return;
                }
                try {
                    int[] vals = hc.snapshotSettings();
                    JSONObject root = new JSONObject();
                    root.put("schema", 1);
                    // Preserve the backup format identifier across product names.
                    root.put("app", "blood-dash");
                    root.put("saved_at", System.currentTimeMillis());
                    int n = Math.min(vals.length, SETTING_KEYS.length);
                    for (int i = 0; i < n; i++) {
                        if (SETTING_BOOL[i]) {
                            root.put(SETTING_KEYS[i], vals[i] != 0);
                        } else {
                            root.put(SETTING_KEYS[i], vals[i]);
                        }
                    }
                    root.put("shortcuts", hc.getShortcutsSerialized());
                    root.put("keymap", hc.getKeymapSerialized());
                    root.put("timezone_override", hc.getTimezoneOverride());
                    SaveResult result = writeExportFile(BACKUP_FILENAME, root.toString(2));
                    if (result == null) {
                        postStatus("Settings backup failed");
                    } else {
                        postStatus(result.onUsb
                                ? "Settings backed up to USB"
                                : "Settings backed up to Downloads/Vuelta");
                    }
                } catch (JSONException e) {
                    Log.w(TAG, "Settings backup encode failed: " + e.getMessage());
                    postStatus("Settings backup failed");
                }
            }
        }, "settings-backup");
        thread.setDaemon(true);
        thread.start();
    }

    public void restoreSettings() {
        if (released) return;
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                File file = findExportFile(DOWNLOAD_SUBDIR, BACKUP_FILENAME);
                // Backups made before the rename use the original directory and filename.
                if (file == null) file = findExportFile("BloodDash", "blood-dash-settings.json");
                if (file == null) {
                    postStatus("No backup file found");
                    return;
                }
                String raw = readTextFile(file, 256 * 1024);
                if (raw == null) {
                    postStatus("Invalid backup file");
                    return;
                }
                final ParsedBackup parsed = parseBackup(raw);
                if (parsed == null) {
                    postStatus("Invalid backup file");
                    return;
                }
                post(new Runnable() {
                    @Override
                    public void run() {
                        Listener l = listener;
                        if (l == null) return;
                        l.onSettingsRestored(parsed.values.clone(), parsed.shortcuts, parsed.timezoneOverride, parsed.keymap);
                        l.onStatusMessage("Settings restored");
                    }
                });
            }
        }, "settings-restore");
        thread.setDaemon(true);
        thread.start();
    }

    private String buildDiagnosticsText(Telemetry t) {
        StringBuilder sb = new StringBuilder(4096);
        SimpleDateFormat ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US);
        sb.append("Vuelta diagnostics\n");
        sb.append("Generated: ").append(ts.format(new Date())).append('\n');
        sb.append("Device: ").append(deviceInfo).append('\n');
        sb.append("Android / ABI: ").append(androidAbi).append('\n');
        sb.append("Kernel: ").append(kernelInfo).append('\n');
        sb.append("App version: ").append(appVersion).append('\n');
        sb.append("Wi-Fi IP: ").append(readWifiIp()).append('\n');
        sb.append("\n[Snapshot]\n");
        sb.append("RAM: ").append(t.ramUsedMb).append(" / ").append(t.ramTotalMb).append(" MB\n");
        sb.append("ZRAM: ").append(t.zramMb).append(" MB\n");
        sb.append("Storage free/total (0.1 GB): ").append(t.storageFreeTenths)
                .append(" / ").append(t.storageTotalTenths).append('\n');
        sb.append("CPU frequency: ").append(t.cpuFreqMhz).append(" MHz\n");
        sb.append("SoC temperature: ").append(t.cpuTempC).append(" C\n");
        sb.append("\n[Non-secret settings]\n");
        HardwareControl hc = hardwareControl;
        if (hc != null) {
            try {
                int[] vals = hc.snapshotSettings();
                int n = Math.min(vals.length, SETTING_KEYS.length);
                for (int i = 0; i < n; i++) {
                    sb.append(SETTING_KEYS[i]).append(": ").append(vals[i]).append('\n');
                }
                sb.append("shortcuts: ").append(hc.getShortcutsSerialized()).append('\n');
                sb.append("keymap: ").append(hc.getKeymapSerialized()).append('\n');
                String tzOverride = hc.getTimezoneOverride();
                if (tzOverride != null && tzOverride.length() > 0) {
                    sb.append("timezone_override: ").append(tzOverride).append('\n');
                }
            } catch (Throwable e) {
                sb.append("(settings unavailable)\n");
            }
        }
        sb.append("\n[Recent logs]\n");
        sb.append(collectScrubbedLogcat());
        return sb.toString();
    }

    private String collectScrubbedLogcat() {
        InputStream is = null;
        java.lang.Process process = null;
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try {
            process = new ProcessBuilder(
                    "logcat", "-d", "-t", "400", "-s",
                    "Vuelta:V", "AndroidRuntime:E", "libc:E")
                    .redirectErrorStream(true)
                    .start();
            is = process.getInputStream();
            byte[] buf = new byte[1024];
            long deadline = SystemClock.elapsedRealtime() + 1800L;
            boolean exited = false;
            while (SystemClock.elapsedRealtime() < deadline && bos.size() < 96 * 1024) {
                while (is.available() > 0) {
                    int n = is.read(buf);
                    if (n > 0) bos.write(buf, 0, n);
                    else break;
                }
                if (!exited) {
                    try {
                        process.exitValue();
                        exited = true;
                    } catch (IllegalThreadStateException e) {
                        try {
                            Thread.sleep(30L);
                        } catch (InterruptedException ignored) {
                        }
                    }
                } else if (is.available() <= 0) {
                    break;
                }
            }
            while (is.available() > 0 && bos.size() < 96 * 1024) {
                int n = is.read(buf);
                if (n <= 0) break;
                bos.write(buf, 0, n);
            }
        } catch (Throwable e) {
            return "(logcat unavailable: " + clean(e.getMessage()) + ")\n";
        } finally {
            if (is != null) {
                try {
                    is.close();
                } catch (IOException ignored) {
                }
            }
            if (process != null) {
                try {
                    process.destroy();
                } catch (Exception ignored) {
                }
            }
        }
        String raw;
        try {
            raw = new String(bos.toByteArray(), "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            raw = new String(bos.toByteArray());
        }
        StringBuilder out = new StringBuilder();
        String[] lines = raw.split("\r?\n");
        for (String line : lines) {
            if (line == null || line.length() == 0) continue;
            if (SENSITIVE_LOG.matcher(line).find()) {
                out.append("[redacted sensitive log line]\n");
            } else {
                out.append(line).append('\n');
            }
        }
        if (out.length() == 0) out.append("(no log lines)\n");
        return out.toString();
    }

    private SaveResult writeExportFile(String filename, String content) {
        try {
            File usb = FilesBridge.getMountedUsbRoot();
            if (usb != null && usb.isDirectory() && usb.canWrite()) {
                File target = new File(usb, filename);
                if (isSafeChild(usb, target) && writeTextFile(target, content)) {
                    return new SaveResult(true);
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            File downloads = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS);
            if (downloads == null) return null;
            if (!downloads.exists()) downloads.mkdirs();
            File dir = new File(downloads, DOWNLOAD_SUBDIR);
            if (!isSafeChild(downloads, dir)) return null;
            if (!dir.exists() && !dir.mkdirs()) return null;
            if (!dir.isDirectory()) return null;
            File target = new File(dir, filename);
            if (!isSafeChild(dir, target)) return null;
            if (writeTextFile(target, content)) {
                return new SaveResult(false);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private File findExportFile(String subdir, String filename) {
        try {
            File usb = FilesBridge.getMountedUsbRoot();
            if (usb != null && usb.isDirectory()) {
                File candidate = new File(usb, filename);
                if (isSafeChild(usb, candidate) && candidate.isFile() && candidate.canRead()) {
                    return candidate;
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            File downloads = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS);
            if (downloads != null) {
                File dir = new File(downloads, subdir);
                if (isSafeChild(downloads, dir)) {
                    File candidate = new File(dir, filename);
                    if (isSafeChild(dir, candidate) && candidate.isFile() && candidate.canRead()) {
                        return candidate;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean isSafeChild(File base, File child) {
        try {
            if (base == null || child == null) return false;
            String basePath = base.getCanonicalPath();
            String childPath = child.getCanonicalPath();
            String prefix = basePath.endsWith(File.separator) ? basePath : basePath + File.separator;
            return childPath.startsWith(prefix);
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean writeTextFile(File file, String content) {
        OutputStreamWriter writer = null;
        try {
            writer = new OutputStreamWriter(new FileOutputStream(file, false), "UTF-8");
            writer.write(content);
            writer.flush();
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            if (writer != null) {
                try {
                    writer.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static String readTextFile(File file, int maxBytes) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(file);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int total = 0;
            while (total < maxBytes) {
                int n = in.read(buf, 0, Math.min(buf.length, maxBytes - total));
                if (n <= 0) break;
                bos.write(buf, 0, n);
                total += n;
            }
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static ParsedBackup parseBackup(String raw) {
        try {
            JSONObject root = new JSONObject(raw);
            if (root.optInt("schema", -1) != 1) return null;
            if (!"blood-dash".equals(root.optString("app", ""))) return null;
            int count = SETTING_KEYS.length;
            int[] vals = new int[count];
            for (int i = 0; i < count; i++) {
                String key = SETTING_KEYS[i];
                if (!root.has(key)) return null;
                Object v = root.opt(key);
                if (SETTING_BOOL[i]) {
                    if (!(v instanceof Boolean)) return null;
                    vals[i] = ((Boolean) v).booleanValue() ? 1 : 0;
                } else {
                    if (!(v instanceof Integer)) return null;
                    int iv = ((Integer) v).intValue();
                    if (!validIntSetting(i, iv)) return null;
                    vals[i] = iv;
                }
            }
            if (!root.has("shortcuts")) return null;
            Object sc = root.opt("shortcuts");
            if (!(sc instanceof String)) return null;
            String shortcuts = (String) sc;
            if (!isValidShortcuts(shortcuts)) return null;
            if (!root.has("timezone_override")) return null;
            Object tzObj = root.opt("timezone_override");
            if (!(tzObj instanceof String)) return null;
            String tzOverride = (String) tzObj;
            if (tzOverride.length() > 0 && !isValidTimeZoneId(tzOverride)) return null;
            String keymap = null;
            if (root.has("keymap")) {
                Object km = root.opt("keymap");
                if (!(km instanceof String)) return null;
                keymap = (String) km;
                if (!isValidKeymap(keymap)) return null;
            }
            return new ParsedBackup(vals, shortcuts, tzOverride, keymap);
        } catch (JSONException e) {
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean validIntSetting(int index, int value) {
        switch (index) {
            case 0:
                return value >= 0 && value <= 8;
            case 2:
            case 3:
            case 4:
                return value >= -12 && value <= 12;
            case 5:
            case 6:
                return value >= -7 && value <= 7;
            case 7:
            case 8:
            case 9:
            case 10:
            case 11:
            case 12:
            case 15:
            case 16:
                return value >= 0 && value <= 100;
            case 14:
            case 19:
            case 26:
            case 33:
            case 34:
                return value >= 0 && value <= 2;
            case 36:
                return value >= 0 && value <= 3;
            case 38:
                return value == 0 || value == 60 || value == 80
                        || value == 100 || value == 120;
            default:
                return false;
        }
    }

    private static boolean isValidTimeZoneId(String tzId) {
        if (tzId == null || tzId.length() == 0) return false;
        if (!tzId.matches("^[A-Za-z0-9_+/-]+$")) return false;
        TimeZone tz = TimeZone.getTimeZone(tzId);
        return tz != null && tzId.equals(tz.getID());
    }

    private static boolean isValidKeymap(String raw) {
        if (raw == null) return false;
        String[] tokens = raw.split(",", -1);
        if (tokens.length != 9) return false;
        for (String s : tokens) {
            try {
                int v = Integer.parseInt(s.trim());
                if (v < 0 || v > 11) return false;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidShortcuts(String raw) {
        if (raw == null) return false;
        String[] parts = raw.split("\\|", -1);
        if (parts.length != 2) return false;
        String[] dock = parts[0].split(",", -1);
        String[] shade = parts[1].split(",", -1);
        if (dock.length != 5 || shade.length != 4) return false;
        for (String s : dock) {
            try {
                int v = Integer.parseInt(s);
                if (v < 0 || v > 9) return false;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        for (String s : shade) {
            try {
                int v = Integer.parseInt(s);
                if (v < 0 || v > 7) return false;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return true;
    }

    private static String runCommandCapture(String[] command, long timeoutMs) {
        java.lang.Process process = null;
        InputStream is = null;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
            is = process.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[256];
            long deadline = SystemClock.elapsedRealtime() + timeoutMs;
            boolean exited = false;
            while (SystemClock.elapsedRealtime() < deadline) {
                while (is.available() > 0) {
                    int n = is.read(buf);
                    if (n > 0 && bos.size() < 4096) bos.write(buf, 0, n);
                    else if (n <= 0) break;
                }
                if (!exited) {
                    try {
                        process.exitValue();
                        exited = true;
                    } catch (IllegalThreadStateException e) {
                        try {
                            Thread.sleep(20L);
                        } catch (InterruptedException ignored) {
                        }
                    }
                } else if (is.available() <= 0) {
                    break;
                }
            }
            return new String(bos.toByteArray(), "UTF-8").trim();
        } catch (Throwable t) {
            return "";
        } finally {
            if (is != null) {
                try {
                    is.close();
                } catch (IOException ignored) {
                }
            }
            if (process != null) {
                try {
                    process.destroy();
                } catch (Exception ignored) {
                }
            }
        }
    }
}
