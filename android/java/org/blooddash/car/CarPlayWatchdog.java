package org.blooddash.car;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.InputStream;
import java.lang.reflect.Method;

/**
 * ZLink CarPlay connection monitor and recovery helper.
 *
 * Tracks com.zjinnova.zlink status broadcasts and the rw.cp.link.state
 * system property. When Bluetooth is connected and CarPlay stays loading for
 * more than 12 seconds the state becomes STUCK and a single clean recovery
 * kick is attempted. Manual root tools restart CarPlay, restart the GOC
 * Bluetooth service or reboot the head unit.
 */
public class CarPlayWatchdog {
    public static final int STATE_OFFLINE = 0;
    public static final int STATE_LOADING = 1;
    public static final int STATE_CONNECTED = 2;
    public static final int STATE_STUCK = 3;

    public interface Listener {
        void onCarPlayStateChanged(int state);
        void onStatusMessage(String message);
    }

    private static final String TAG = "BloodDash";
    private static final String ZLINK_PACKAGE = "com.zjinnova.zlink";
    private static final String ZLINK_MAIN = "com.zjinnova.android.zlink.features.main.MainActivity";
    private static final String ZLINK_ACTION = "com.zjinnova.zlink";
    private static final long STUCK_TIMEOUT_MS = 12000L;
    private static final long POLL_INTERVAL_MS = 2000L;
    private static final long COMMAND_TIMEOUT_MS = 5000L;

    private final Context context;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Listener listener;
    private BluetoothBridge bluetoothBridge;

    private int state = STATE_OFFLINE;
    private volatile boolean autoLaunchCarPlay = true;
    private boolean started = false;
    private boolean released = false;
    private boolean loadingWatchPending = false;
    private boolean kickSent = false;

    private final Runnable stuckRunnable = new Runnable() {
        @Override
        public void run() {
            loadingWatchPending = false;
            if (released) return;
            if (state != STATE_LOADING) return;
            setState(STATE_STUCK);
            if (!kickSent) {
                kickSent = true;
                cleanRecoveryKick();
            }
            notifyStatus("CarPlay recovery kick sent");
        }
    };

    private final Runnable pollRunnable = new Runnable() {
        @Override
        public void run() {
            if (released) return;
            pollLinkProperty();
            mainHandler.postDelayed(this, POLL_INTERVAL_MS);
        }
    };

    private final BroadcastReceiver zlinkReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            if (released || intent == null) return;
            handleBroadcast(intent);
        }
    };

    public CarPlayWatchdog(Context context) {
        this.context = context.getApplicationContext();
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void setBluetoothBridge(BluetoothBridge bridge) {
        this.bluetoothBridge = bridge;
    }

    public void setAutoLaunchCarPlay(boolean enabled) {
        this.autoLaunchCarPlay = enabled;
        if (!enabled) {
            cancelLoadingWatch();
        }
    }

    public void start() {
        if (started || released) return;
        started = true;
        IntentFilter filter = new IntentFilter(ZLINK_ACTION);
        filter.addAction("com.zjinnova.zlink.action.BACKCAR_START");
        try {
            context.registerReceiver(zlinkReceiver, filter);
        } catch (Exception e) {
            Log.w(TAG, "Unable to register ZLink receiver: " + e.getMessage());
        }
        mainHandler.postDelayed(pollRunnable, POLL_INTERVAL_MS);
    }

    public int getState() {
        return state;
    }

    public void onBluetoothStateChanged(int btState) {
        if (released) return;
        if (btState == BluetoothBridge.BT_CONNECTED) {
            if (!autoLaunchCarPlay) return;
            if (state == STATE_OFFLINE) {
                startLoadingWatch();
            } else if (state == STATE_LOADING && !loadingWatchPending) {
                startLoadingWatch();
            }
        } else {
            cancelLoadingWatch();
            if (state == STATE_LOADING || state == STATE_STUCK) {
                kickSent = false;
                setState(STATE_OFFLINE);
            }
        }
    }

    private void handleBroadcast(Intent intent) {
        String action = intent.getAction();
        if (!ZLINK_ACTION.equals(action)) return;
        String status = intent.getStringExtra("status");
        if (status == null) return;
        if ("CONNECTED".equalsIgnoreCase(status)) {
            cancelLoadingWatch();
            kickSent = false;
            setState(STATE_CONNECTED);
        } else if ("DISCONNECT".equalsIgnoreCase(status)) {
            cancelLoadingWatch();
            kickSent = false;
            setState(STATE_OFFLINE);
            if (autoLaunchCarPlay && isBluetoothConnected()) {
                startLoadingWatch();
            }
        } else if ("PHONE_CALL_ON".equalsIgnoreCase(status) || "PHONE_CALL_OFF".equalsIgnoreCase(status)) {
            // Call state is handled by the stock Bluetooth bridge; link state stays unchanged.
        }
    }

    private void pollLinkProperty() {
        if (!autoLaunchCarPlay) return;
        String linkState = getSystemProperty("rw.cp.link.state");
        if ("1".equals(linkState)) {
            if (state == STATE_OFFLINE) {
                startLoadingWatch();
            }
        }
    }

    private boolean isBluetoothConnected() {
        BluetoothBridge bridge = bluetoothBridge;
        return bridge != null && bridge.getBtState() == BluetoothBridge.BT_CONNECTED;
    }

    private void startLoadingWatch() {
        if (released) return;
        if (state == STATE_CONNECTED) return;
        if (!loadingWatchPending) {
            loadingWatchPending = true;
            mainHandler.postDelayed(stuckRunnable, STUCK_TIMEOUT_MS);
        }
        if (state != STATE_LOADING) {
            setState(STATE_LOADING);
        }
    }

    private void cancelLoadingWatch() {
        loadingWatchPending = false;
        mainHandler.removeCallbacks(stuckRunnable);
    }

    private void setState(int newState) {
        if (state == newState) return;
        state = newState;
        Listener l = listener;
        if (l != null) l.onCarPlayStateChanged(newState);
    }

    private void cleanRecoveryKick() {
        try {
            Intent service = new Intent("zjinnova.android.intent.action.ZLINK_SERVICE");
            service.setPackage(ZLINK_PACKAGE);
            context.startService(service);
        } catch (Exception ignored) {
        }
        try {
            Intent daemon = new Intent("zjinnova.android.intent.action.START_DAEMON_SERVICE");
            daemon.setPackage(ZLINK_PACKAGE);
            context.sendBroadcast(daemon);
        } catch (Exception ignored) {
        }
    }

    // ---------------------------------------------------------------- recovery

    public void restartCarPlay() {
        if (released) return;
        notifyStatus("Restarting CarPlay");
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = runRootOrSh("am force-stop " + ZLINK_PACKAGE
                        + "; setprop ctl.restart z-link; setprop ctl.restart z-mdnsd");
                sleepQuietly(1200L);
                if (!ok) {
                    postStatus("CarPlay restart failed (root unavailable)");
                    return;
                }
                boolean started = runRootOrSh("am start -n " + ZLINK_PACKAGE + "/" + ZLINK_MAIN);
                if (!started) {
                    started = launchZlinkFromApp();
                }
                if (started) {
                    postStatus("CarPlay restarted");
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            kickSent = false;
                            if (isBluetoothConnected()) {
                                cancelLoadingWatch();
                                startLoadingWatch();
                            } else {
                                cancelLoadingWatch();
                                setState(STATE_OFFLINE);
                            }
                        }
                    });
                } else {
                    postStatus("CarPlay restarted (launch failed)");
                }
            }
        }, "carplay-restart").start();
    }

    public void restartBluetooth() {
        if (released) return;
        notifyStatus("Restarting Bluetooth");
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = runRootOrSh("setprop ctl.restart gocsdk_xr829; am force-stop com.bt.bc03");
                sleepQuietly(1200L);
                if (!ok) {
                    postStatus("Bluetooth restart failed (root unavailable)");
                    return;
                }
                boolean restarted = runRootOrSh("am startservice -a com.bt.ACTION_START_SERVICE "
                        + "-n com.bt.bc03/com.bt.bc03.BTService");
                final BluetoothBridge bridge = bluetoothBridge;
                if (bridge != null) {
                    mainHandler.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            if (!released) bridge.reconnect();
                        }
                    }, 300L);
                }
                postStatus(restarted ? "Bluetooth restarted" : "Bluetooth restarted (service not started)");
            }
        }, "bt-restart").start();
    }

    public void rebootUnit() {
        if (released) return;
        if (isEmulator()) {
            notifyStatus("Reboot requested (emulator mock)");
            return;
        }
        notifyStatus("Rebooting");
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = runRootOrSh("svc power reboot");
                if (!ok) {
                    postStatus("Reboot failed (root unavailable)");
                }
            }
        }, "unit-reboot").start();
    }

    private boolean launchZlinkFromApp() {
        try {
            Intent intent = new Intent();
            intent.setComponent(new ComponentName(ZLINK_PACKAGE, ZLINK_MAIN));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "ZLink launch failed: " + e.getMessage());
            return false;
        }
    }

    private boolean runRootOrSh(String script) {
        ShellResult root = exec(new String[]{"su", "-c", script});
        if (root.started && root.exit == 0 && !looksLikeFailure(root.output)) {
            return true;
        }
        ShellResult sh = exec(new String[]{"sh", "-c", script});
        return sh.started && sh.exit == 0 && !looksLikeFailure(sh.output);
    }

    private static boolean looksLikeFailure(String output) {
        if (output == null || output.length() == 0) return false;
        String lower = output.toLowerCase();
        return lower.contains("permission denied")
                || lower.contains("operation not permitted")
                || lower.contains("securityexception")
                || lower.contains("not found")
                || lower.contains("unknown package")
                || lower.contains("can't find service")
                || lower.contains("error:")
                || lower.contains("failed");
    }

    private static class ShellResult {
        boolean started;
        int exit;
        String output;
    }

    private static ShellResult exec(String[] argv) {
        ShellResult result = new ShellResult();
        result.output = "";
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(argv);
            pb.redirectErrorStream(true);
            process = pb.start();
            final Process proc = process;
            final StringBuilder out = new StringBuilder();
            Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    InputStream is = proc.getInputStream();
                    byte[] buf = new byte[256];
                    try {
                        int n;
                        while ((n = is.read(buf)) >= 0) {
                            if (out.length() < 1024) {
                                out.append(new String(buf, 0, n, "UTF-8"));
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
            }, "shell-reader");
            reader.setDaemon(true);
            reader.start();
            result.started = true;

            long deadline = System.currentTimeMillis() + COMMAND_TIMEOUT_MS;
            boolean finished = false;
            while (System.currentTimeMillis() < deadline) {
                try {
                    result.exit = process.exitValue();
                    finished = true;
                    break;
                } catch (IllegalThreadStateException e) {
                    try {
                        Thread.sleep(50L);
                    } catch (InterruptedException ignored) {
                    }
                }
            }
            if (!finished) {
                process.destroy();
                result.exit = -1;
            }
            try {
                reader.join(300L);
            } catch (InterruptedException ignored) {
            }
            result.output = out.toString();
        } catch (Exception e) {
            result.started = false;
            result.exit = -1;
        } finally {
            if (process != null) {
                try {
                    process.destroy();
                } catch (Exception ignored) {
                }
            }
        }
        return result;
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    private void postStatus(final String message) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                notifyStatus(message);
            }
        });
    }

    private void notifyStatus(String message) {
        Listener l = listener;
        if (l != null) l.onStatusMessage(message);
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

    public void release() {
        if (released) return;
        released = true;
        cancelLoadingWatch();
        mainHandler.removeCallbacksAndMessages(null);
        try {
            context.unregisterReceiver(zlinkReceiver);
        } catch (Exception ignored) {
        }
    }
}
