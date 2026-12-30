package org.blooddash.car;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * GOC Bluetooth controller for K2001N head units.
 *
 * Real hardware path: talks AT# over /dev/goc_serial and listens to the stock
 * com.bt.* / com.nwd.* broadcasts as a fallback when the UART is held by
 * com.bt.bc03. On an emulator with neither interface present it runs a small
 * mock state machine so every dashboard flow can be exercised.
 */
public class BluetoothBridge {
    public static final int BT_DISCONNECTED = 0;
    public static final int BT_CONNECTING = 1;
    public static final int BT_CONNECTED = 2;
    public static final int BT_PAIRING = 3;

    public static final int CALL_NONE = 0;
    public static final int CALL_INCOMING = 1;
    public static final int CALL_ACTIVE = 2;

    public static final int MAX_PAIRED = 4;
    public static final int MAX_DISCOVERED = 16;

    public static final int CMD_BT_PAIR_DEVICE = 5201;
    public static final int CMD_BT_SET_NAME = 5202;
    public static final int CMD_BT_SET_PIN = 5203;
    public static final int CMD_BT_SET_PREFERRED = 5204;
    public static final int CMD_BT_SEND_DTMF = 5205;

    public interface Listener {
        void onBluetoothStateChanged();
    }

    private static final String TAG = "BloodDash";
    private static final String GOC_SERIAL = "/dev/goc_serial";
    private static final String BC03_PACKAGE = "com.bt.bc03";
    private static final String BT_SERVICE_CLASS = "com.bt.bc03.BTService";
    private static final String PREFS_NAME = "blood_dash_bt";
    private static final String PREF_DEVICE_NAME = "bt_device_name";
    private static final String LEGACY_PREF_PIN = "bt_pin";
    private static final String PREF_PREFERRED_MAC = "bt_preferred_mac";
    private static final String PREF_AUTO_ANSWER = "bt_auto_answer";
    private static final String[] BT_FEATURE_STUBS = {
            "com.bt.bc03.BTFeature$Stub",
            "com.bt.BTFeature$Stub",
            "com.bt.bc03.BTManager$Stub",
            "com.bt.bc03.IBTFeature$Stub"
    };

    private static final String ACTION_BT_START_SERVICE = "com.bt.ACTION_START_SERVICE";
    private static final String ACTION_BT_STATE_CHANGE = "com.bt.ACTION_BT_STATE_CHANGE";
    private static final String ACTION_BT_CONNECTION_CHANGE = "com.bt.ACTION_BT_CONNECTION_CHANGE";
    private static final String ACTION_BT_HFP_ESTABLISHED = "com.bt.ACTION_BT_HFP_ESTABLISHED";
    private static final String ACTION_BT_HFP_RELEASE = "com.bt.ACTION_BT_HFP_RELEASE";
    private static final String ACTION_A2DP_ESTABLISHED = "com.bt.ACTION_A2DP_ESTABLISHED";
    private static final String ACTION_A2DP_RELEASE = "com.bt.ACTION_A2DP_RELEASE";
    private static final String ACTION_AVRCP_ESTABLISHED = "com.bt.ACTION_AVRCP_ESTABLISHED";
    private static final String ACTION_AVRCP_RELEASE = "com.bt.ACTION_AVRCP_RELEASE";
    private static final String ACTION_AVRCP_MUSIC_ID3 = "com.bt.ACTION_AVRCP_MUSIC_ID3";
    private static final String ACTION_BT_MUSIC_PLAY = "com.bt.ACTION_BT_MUSIC_PLAY";
    private static final String ACTION_BT_MUSIC_PAUSE = "com.bt.ACTION_BT_MUSIC_PAUSE";
    private static final String ACTION_BT_CONNECTING = "com.bt.ACTION_BT_CONNECTING";
    private static final String ACTION_BT_MUSIC_CONNECTING = "com.bt.ACTION_BT_MUSIC_CONNECTING";
    private static final String ACTION_GET_PAIR_DEVICE_RECORD = "com.bt.ACTION_GET_PAIR_DEVICE_RECORD";
    private static final String ACTION_QUERY_A2DP_ID3 = "com.nwd.ACTION_QUERY_A2DP_ID3";
    private static final String ACTION_A2DP_CONTROL = "com.nwd.ACTION_A2DP_CONTROL_COMMAND";
    private static final String ACTION_DISCONNECT_BT = "com.nwd.ACTION_DICONNECT_BT_COMMAND";
    private static final String ACTION_BT_VOICE_DIAL = "com.nwd.ACTION_BT_VOICE_DIAL";
    private static final String ACTION_HFP_OPERATION = "com.nwd.bluetooth.hfp.operation";
    private static final String ACTION_BT_INCOMING_CALL = "com.bt.ACTION_BT_INCOMING_CALL";
    private static final String ACTION_BT_INCOMING_NUMBER = "com.bt.ACTION_BT_INCOMING_NUMBER";
    private static final String ACTION_BT_INCOMING_NAME = "com.bt.ACTION_BT_INCOMING_NAME";
    private static final String ACTION_BT_OUTGOING_CALL = "com.bt.ACTION_BT_OUTGOING_CALL";
    private static final String ACTION_BT_OUTGOING_NUMBER = "com.bt.ACTION_BT_OUTGOING_NUMBER";
    private static final String ACTION_BT_OUTGOING_NAME = "com.bt.ACTION_BT_OUTGOING_NAME";
    private static final String ACTION_BT_BEGIN_CALL_ONLINE = "com.bt.ACTION_BT_BEGIN_CALL_ONLINE";
    private static final String ACTION_BT_END_CALL = "com.bt.ACTION_BT_END_CALL";
    private static final String ACTION_MCU_STATE_CHANGE = "com.nwd.action.ACTION_MCU_STATE_CHANGE";
    private static final String ACTION_BT_DEVICE_FOUND = "com.bt.ACTION_BT_DEVICE_FOUND";
    private static final String ACTION_BT_DISCOVER_START = "com.bt.ACTION_BT_DISCOVER_START";
    private static final String ACTION_BT_DISCOVER_FINISH = "com.bt.ACTION_BT_DISCOVER_FINISH";
    private static final String ACTION_BT_VOICE_AT_CAR = "com.nwd.ACTION_BT_VOICE_AT_CAR";
    private static final String ACTION_BT_VOICE_AT_PHONE = "com.nwd.ACTION_BT_VOICE_AT_PHONE";
    private static final String ACTION_BT_POWER_RESET = "com.nwd.ACTION_BT_POWER_RESET";

    private static final long RECONNECT_BASE_MS = 2000L;
    private static final long RECONNECT_MAX_MS = 30000L;

    private static final String[] MOCK_TRACK_TITLES = {
            "Neon Drive", "Night Circuit", "Open Road", "City Lights", "Horizon"
    };
    private static final String[] MOCK_TRACK_ARTISTS = {
            "Synthwave Radio", "Analog Waves", "Midnight FM", "Coastal Beats", "Afterglow"
    };
    private static final int[] MOCK_TRACK_DURATIONS = {
            224, 198, 246, 212, 185
    };

    private final Context context;
    private final AudioManager audioManager;
    private final SharedPreferences prefs;
    private final BluetoothAdapter bluetoothAdapter;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Listener listener;

    private boolean started = false;
    private volatile boolean released = false;
    private boolean mockMode = false;
    private boolean serialEnabled = false;
    private boolean btServicePresent = false;
    private volatile boolean serialAvailable = false;

    private int btState = BT_DISCONNECTED;
    private boolean isPlaying = false;
    private String btDevice = "Not connected";
    private String trackTitle = "Not Playing";
    private String trackArtist = "Bluetooth Audio";
    private String statusToast = "";
    private final List<String> pairedNames = new ArrayList<String>();
    private final List<String> pairedAddrs = new ArrayList<String>();
    private int activePairedIdx = 0;
    private String activeAddr = "";
    private boolean btEnabled = true;
    private boolean autoAnswer = false;
    private String btDeviceName = "Lifan 320";
    private String btPin = "1234";
    private String preferredMac = "";
    private boolean callAudioOnPhone = false;
    private boolean scanning = false;
    private final List<String> discoveredNames = new ArrayList<String>();
    private final List<String> discoveredAddrs = new ArrayList<String>();
    private int mockScanToken = 0;
    private int scanSessionToken = 0;
    private int pairSessionToken = 0;
    private boolean androidDiscoveryActive = false;
    private Object btFeature = null;
    private boolean btFeatureBound = false;
    private boolean btFeatureAvailable = false;

    private boolean hfpLinked = false;
    private boolean a2dpLinked = false;
    private boolean avrcpLinked = false;

    private int callState = CALL_NONE;
    private String callCaller = "";
    private long callStartElapsedMs = 0L;
    private boolean callMuted = false;

    private int trackElapsedSec = 0;
    private int trackDurationSec = 0;
    private long trackAnchorElapsedMs = 0L;

    private volatile boolean autoReconnect = true;
    private boolean manualDisconnect = false;
    private boolean reconnectPending = false;
    private int reconnectAttempts = 0;

    private int mockConnectToken = 0;
    private int mockTrackIdx = 0;
    private int mockPairToken = 0;
    private int pairingReturnState = BT_DISCONNECTED;

    private final LinkedBlockingQueue<String> writeQueue = new LinkedBlockingQueue<String>(64);
    private volatile InputStream serialIn;
    private volatile OutputStream serialOut;
    private Thread serialWriterThread;
    private Thread serialReaderThread;

    private final Runnable reconnectRunnable = new Runnable() {
        @Override
        public void run() {
            synchronized (BluetoothBridge.this) {
                reconnectPending = false;
                if (released || !autoReconnect) return;
                if (isConnected() || pairedNames.isEmpty() || manualDisconnect) return;
                reconnectAttempts++;
                if (mockMode) {
                    mockConnect(activePairedIdx, true);
                    return;
                }
                setBtState(BT_CONNECTING);
                setToast("Reconnecting Bluetooth");
                if (serialAvailable) {
                    sendAt("AT#MG");
                    String rAddr = reconnectAddress();
                    if (rAddr.length() == 12) {
                        sendAt("AT#MI" + rAddr);
                    } else {
                        sendAt("AT#MI");
                    }
                    sendAt("AT#DC");
                } else {
                    reconnectViaBroadcast();
                }
                notifyState();
                if (!isConnected()) {
                    scheduleReconnectNext();
                }
            }
        }
    };

    private final BroadcastReceiver btReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            handleBroadcast(intent);
        }
    };

    private final ServiceConnection btFeatureConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            Object feature = null;
            for (int i = 0; i < BT_FEATURE_STUBS.length && feature == null; i++) {
                try {
                    Class<?> stub = Class.forName(BT_FEATURE_STUBS[i]);
                    Method asInterface = stub.getMethod("asInterface", IBinder.class);
                    Object candidate = asInterface.invoke(null, service);
                    if (candidate != null) feature = candidate;
                } catch (Throwable ignored) {
                }
            }
            synchronized (BluetoothBridge.this) {
                btFeature = feature;
                btFeatureAvailable = feature != null;
            }
            postNotifyState();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            synchronized (BluetoothBridge.this) {
                btFeature = null;
                btFeatureAvailable = false;
            }
            postNotifyState();
        }
    };

    public BluetoothBridge(Context context) {
        this.context = context.getApplicationContext();
        this.audioManager = (AudioManager) this.context.getSystemService(Context.AUDIO_SERVICE);
        this.prefs = this.context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        BluetoothAdapter adapter = null;
        try {
            adapter = BluetoothAdapter.getDefaultAdapter();
        } catch (Throwable ignored) {
        }
        this.bluetoothAdapter = adapter;
        String storedName = prefs.getString(PREF_DEVICE_NAME, "Lifan 320");
        if (storedName == null || storedName.trim().length() == 0) storedName = "Lifan 320";
        btDeviceName = storedName;
        // PIN is session/serial-only; remove any legacy plaintext value from older installs.
        prefs.edit().remove(LEGACY_PREF_PIN).apply();
        btPin = "1234";
        String storedMac = prefs.getString(PREF_PREFERRED_MAC, "");
        preferredMac = normalizeMac(storedMac);
        autoAnswer = prefs.getBoolean(PREF_AUTO_ANSWER, false);
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void setAutoReconnect(boolean enabled) {
        this.autoReconnect = enabled;
        if (!enabled) {
            cancelReconnect();
        }
    }

    public void start() {
        if (started || released) return;
        started = true;

        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(ACTION_BT_STATE_CHANGE);
        filter.addAction(ACTION_BT_CONNECTION_CHANGE);
        filter.addAction(ACTION_BT_HFP_ESTABLISHED);
        filter.addAction(ACTION_BT_HFP_RELEASE);
        filter.addAction(ACTION_A2DP_ESTABLISHED);
        filter.addAction(ACTION_A2DP_RELEASE);
        filter.addAction(ACTION_AVRCP_ESTABLISHED);
        filter.addAction(ACTION_AVRCP_RELEASE);
        filter.addAction(ACTION_AVRCP_MUSIC_ID3);
        filter.addAction(ACTION_BT_MUSIC_PLAY);
        filter.addAction(ACTION_BT_MUSIC_PAUSE);
        filter.addAction(ACTION_BT_CONNECTING);
        filter.addAction(ACTION_BT_MUSIC_CONNECTING);
        filter.addAction(ACTION_GET_PAIR_DEVICE_RECORD);
        filter.addAction(ACTION_BT_INCOMING_CALL);
        filter.addAction(ACTION_BT_INCOMING_NUMBER);
        filter.addAction(ACTION_BT_INCOMING_NAME);
        filter.addAction(ACTION_BT_OUTGOING_CALL);
        filter.addAction(ACTION_BT_OUTGOING_NUMBER);
        filter.addAction(ACTION_BT_OUTGOING_NAME);
        filter.addAction(ACTION_BT_BEGIN_CALL_ONLINE);
        filter.addAction(ACTION_BT_END_CALL);
        filter.addAction(ACTION_MCU_STATE_CHANGE);
        filter.addAction(ACTION_BT_DEVICE_FOUND);
        filter.addAction(ACTION_BT_DISCOVER_START);
        filter.addAction(ACTION_BT_DISCOVER_FINISH);
        filter.addAction(ACTION_BT_VOICE_AT_CAR);
        filter.addAction(ACTION_BT_VOICE_AT_PHONE);
        filter.addAction(BluetoothDevice.ACTION_FOUND);
        filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED);
        filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
        filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        context.registerReceiver(btReceiver, filter);

        boolean hasSerial = new File(GOC_SERIAL).exists();
        boolean bc03Active = isBc03Active();
        if (!hasSerial && !bc03Active) {
            mockMode = true;
            initMockState();
            return;
        }

        mockMode = false;
        btServicePresent = bc03Active;
        // The stock com.bt.bc03 service owns /dev/goc_serial. Opening it here would
        // create a competing UART reader and corrupt firmware frames.
        serialEnabled = hasSerial && !bc03Active;
        if (serialEnabled) {
            startSerialThreads();
            sendAt("AT#MG");
            sendAt("AT#CY");
            sendAt("AT#MV");
            sendAt("AT#MX");
            sendAt("AT#MX0");
            sendAt("AT#MM");
            sendAt("AT#MN");
            sendAt("AT#MF");
        } else {
            broadcastQueryId3();
        }
        if (btServicePresent) {
            bindBtFeature();
        }
    }

    private void bindBtFeature() {
        if (btFeatureBound || released) return;
        try {
            Intent intent = new Intent(ACTION_BT_START_SERVICE);
            intent.setClassName(BC03_PACKAGE, BT_SERVICE_CLASS);
            btFeatureBound = context.bindService(intent, btFeatureConnection, Context.BIND_AUTO_CREATE);
        } catch (Throwable t) {
            btFeatureBound = false;
            Log.w(TAG, "BTFeature bind failed: " + t.getMessage());
        }
    }

    private boolean isBc03Active() {
        try {
            PackageManager pm = context.getPackageManager();
            ApplicationInfo info = pm.getApplicationInfo(BC03_PACKAGE, 0);
            if (!info.enabled) return false;
            int setting = pm.getApplicationEnabledSetting(BC03_PACKAGE);
            return setting != PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                    && setting != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
                    && setting != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean hasCommandTransport() {
        return mockMode || serialAvailable || btServicePresent;
    }

    private void reportServiceUnavailable() {
        statusToast = "Bluetooth service unavailable";
        notifyState();
    }

    private void reportSerialUnavailable() {
        if (!btServicePresent && bluetoothAdapter == null) {
            statusToast = "Bluetooth service unavailable";
        } else {
            statusToast = "Requires serial BT control";
        }
        notifyState();
    }

    private void postNotifyState() {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (!released) notifyState();
            }
        });
    }

    private static String normalizeMac(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == ':' || c == '-' || c == ' ') continue;
            if ((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')) {
                sb.append(Character.toUpperCase(c));
            } else {
                return "";
            }
        }
        return sb.length() == 12 ? sb.toString() : "";
    }

    private static boolean isValidPin(String pin) {
        if (pin == null) return false;
        if (pin.length() < 4 || pin.length() > 8) return false;
        for (int i = 0; i < pin.length(); i++) {
            char c = pin.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    private static String cleanDeviceName(String raw) {
        if (raw == null) return "";
        String trimmed = raw.replace("\r", "").replace("\n", "").trim();
        if (trimmed.length() == 0) return "";
        if (trimmed.getBytes(StandardCharsets.UTF_8).length > 32) return "";
        return trimmed;
    }

    private boolean invokeBtFeature(String method, Class<?>[] params, Object... args) {
        Object feature = btFeature;
        if (feature == null) return false;
        try {
            Method m = feature.getClass().getMethod(method, params);
            Object result = m.invoke(feature, args);
            if (result instanceof Boolean) return ((Boolean) result).booleanValue();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "BTFeature." + method + " failed");
            return false;
        }
    }

    private boolean isAdapterEnabledSafe() {
        if (bluetoothAdapter == null) return false;
        try {
            return bluetoothAdapter.isEnabled();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public synchronized boolean isMockMode() {
        return mockMode;
    }

    public synchronized String[] getPairedMacs() {
        return pairedAddrs.toArray(new String[0]);
    }

    public synchronized String getDiscoveredDevicesText() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < discoveredAddrs.size() && i < MAX_DISCOVERED; i++) {
            if (i > 0) sb.append('\n');
            String name = discoveredNames.get(i);
            if (name == null || name.length() == 0) name = discoveredAddrs.get(i);
            sb.append(name);
            sb.append('\t');
            sb.append(discoveredAddrs.get(i));
        }
        return sb.toString();
    }

    public synchronized boolean isBtEnabled() {
        return btEnabled;
    }

    public synchronized boolean isAutoAnswer() {
        return autoAnswer;
    }

    public synchronized boolean isScanning() {
        return scanning;
    }

    public synchronized boolean isSerialAvailable() {
        return serialAvailable;
    }

    public synchronized boolean isFeatureAvailable() {
        return btFeatureAvailable;
    }

    public synchronized boolean isAdapterAvailable() {
        return bluetoothAdapter != null;
    }

    public synchronized boolean isServiceAvailable() {
        return btServicePresent;
    }

    public synchronized String getBtDeviceName() {
        return btDeviceName;
    }

    public synchronized String getBtPin() {
        return btPin;
    }

    public synchronized String getPreferredMac() {
        return preferredMac;
    }

    public synchronized boolean isCallAudioOnPhone() {
        return callAudioOnPhone;
    }

    public synchronized boolean isConnected() {
        return btState == BT_CONNECTED;
    }

    public synchronized int getBtState() {
        return btState;
    }

    public synchronized boolean isPlaying() {
        return isPlaying;
    }

    public synchronized String getBtDevice() {
        return btDevice;
    }

    public synchronized String getTrackTitle() {
        return trackTitle;
    }

    public synchronized String getTrackArtist() {
        return trackArtist;
    }

    public synchronized String getStatusToast() {
        return statusToast;
    }

    public synchronized int getActivePairedIdx() {
        return activePairedIdx;
    }

    public synchronized String[] getPairedNames() {
        return pairedNames.toArray(new String[0]);
    }

    public synchronized int getCallState() {
        return callState;
    }

    public synchronized String getCallCaller() {
        if (callState == CALL_NONE) return "";
        return (callCaller == null || callCaller.length() == 0) ? "Caller" : callCaller;
    }

    public synchronized int getCallElapsedSec() {
        if (callState != CALL_ACTIVE || callStartElapsedMs <= 0L) return 0;
        long sec = (SystemClock.elapsedRealtime() - callStartElapsedMs) / 1000L;
        return sec < 0L ? 0 : (int) Math.min((long) Integer.MAX_VALUE, sec);
    }

    public synchronized boolean isCallMuted() {
        return callMuted;
    }

    public synchronized int getTrackElapsedSec() {
        if (isPlaying && trackAnchorElapsedMs > 0L) {
            long delta = Math.max(0L, (SystemClock.elapsedRealtime() - trackAnchorElapsedMs) / 1000L);
            long cur = (long) trackElapsedSec + delta;
            if (trackDurationSec > 0 && cur > trackDurationSec) {
                return trackDurationSec;
            }
            return (int) Math.min((long) Integer.MAX_VALUE, cur);
        }
        return trackElapsedSec;
    }

    public synchronized int getTrackDurationSec() {
        return trackDurationSec;
    }

    // ---------------------------------------------------------------- commands

    public synchronized void enterPairMode() {
        manualDisconnect = false;
        final int pairToken = ++pairSessionToken;
        if (btState != BT_PAIRING) {
            pairingReturnState = btState;
        }
        if (mockMode) {
            final int token = ++mockPairToken;
            btState = BT_PAIRING;
            statusToast = "Pairing mode active";
            notifyState();
            mainHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    synchronized (BluetoothBridge.this) {
                        if (released || !mockMode || token != mockPairToken || btState != BT_PAIRING) return;
                        if (pairedNames.size() >= MAX_PAIRED) {
                            statusToast = "Pairing mode: list full";
                            notifyState();
                            return;
                        }
                        String name = "New Phone";
                        int suffix = 2;
                        while (pairedNames.contains(name)) {
                            name = "New Phone " + suffix;
                            suffix++;
                        }
                        pairedNames.add(name);
                        pairedAddrs.add(String.format("0000%08X", pairedNames.size() * 0x11111111));
                        statusToast = "Paired " + name;
                        notifyState();
                    }
                }
            }, 2200L);
            mainHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    synchronized (BluetoothBridge.this) {
                        if (released || !mockMode || token != mockPairToken || btState != BT_PAIRING) return;
                        if (pairingReturnState == BT_CONNECTED && !pairedNames.isEmpty()) {
                            activePairedIdx = clampIndex(activePairedIdx);
                            activeAddr = pairedAddrs.get(activePairedIdx);
                            btDevice = pairedNames.get(activePairedIdx);
                            btState = BT_CONNECTED;
                            setPlayingState(true);
                        } else {
                            btState = BT_DISCONNECTED;
                        }
                        statusToast = "Pairing mode ended";
                        notifyState();
                    }
                }
            }, 5000L);
            return;
        }

        if (!serialAvailable) {
            setToast("Pairing mode requires serial BT control");
            notifyState();
            return;
        }
        btState = BT_PAIRING;
        setToast("Pairing mode active");
        sendAt("AT#DS1");
        sendAt("AT#SD");
        notifyState();
        mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                synchronized (BluetoothBridge.this) {
                    if (released || mockMode || pairToken != pairSessionToken) return;
                    if (serialAvailable) sendAt("AT#DS0");
                    finishPairingState();
                }
            }
        }, 60000L);
    }

    private synchronized void finishPairingState() {
        if (btState != BT_PAIRING) return;
        if (hfpLinked || a2dpLinked || avrcpLinked) {
            btState = BT_CONNECTED;
        } else {
            btState = pairedNames.isEmpty() ? BT_DISCONNECTED : pairingReturnState;
            if (btState == BT_PAIRING) btState = BT_DISCONNECTED;
            if (btState == BT_CONNECTED) btState = BT_DISCONNECTED;
        }
        notifyState();
    }

    public synchronized void reconnect() {
        manualDisconnect = false;
        cancelReconnect();
        if (mockMode) {
            activePairedIdx = clampIndex(activePairedIdx);
            if (pairedNames.isEmpty()) {
                statusToast = "No paired device";
                notifyState();
                return;
            }
            mockConnect(activePairedIdx, true);
            return;
        }
        if (pairedNames.isEmpty()) {
            setToast("No paired device");
            notifyState();
            return;
        }
        setBtState(BT_CONNECTING);
        setToast("Reconnecting Bluetooth");
        if (serialAvailable) {
            sendAt("AT#MG");
            String rAddr = reconnectAddress();
            if (rAddr.length() == 12) {
                sendAt("AT#MI" + rAddr);
            } else {
                sendAt("AT#MI");
            }
            sendAt("AT#DC");
        } else {
            reconnectViaBroadcast();
        }
        notifyState();
    }

    public synchronized void disconnect() {
        manualDisconnect = true;
        cancelReconnect();
        mockConnectToken++;
        if (mockMode) {
            hfpLinked = false;
            a2dpLinked = false;
            avrcpLinked = false;
            setDisconnectedState();
            statusToast = "Bluetooth disconnected";
            notifyState();
            return;
        }
        if (serialAvailable) {
            sendAt("AT#CD");
            sendAt("AT#DA");
        }
        Intent intent = new Intent(ACTION_DISCONNECT_BT);
        context.sendBroadcast(intent);
        hfpLinked = false;
        a2dpLinked = false;
        avrcpLinked = false;
        setDisconnectedState();
        statusToast = "Bluetooth disconnected";
        notifyState();
    }

    public synchronized void connectDevice(int index) {
        if (mockMode) {
            manualDisconnect = false;
            mockConnect(index, true);
            return;
        }
        int idx = index;
        if (idx < 0 || idx >= pairedNames.size()) {
            setToast("No paired device");
            notifyState();
            return;
        }
        manualDisconnect = false;
        cancelReconnect();
        activePairedIdx = idx;
        activeAddr = pairedAddrs.get(idx);
        setBtState(BT_CONNECTING);
        btDevice = pairedNames.get(idx);
        setToast("Connecting to " + btDevice);
        if (serialAvailable) {
            if (activeAddr.length() == 12) {
                sendAt("AT#MI" + activeAddr);
                sendAt("AT#DC" + activeAddr);
            } else {
                sendAt("AT#SC" + (idx + 1));
            }
        } else {
            reconnectViaBroadcast();
        }
        notifyState();
        scheduleReconnect(9000L);
    }

    public synchronized void forgetDevice(int index) {
        if (index < 0 || index >= pairedNames.size()) {
            setToast("No device to forget");
            notifyState();
            return;
        }
        if (!mockMode && !serialAvailable && btServicePresent) {
            setToast("Unpair unavailable while stock BT service owns radio");
            notifyState();
            return;
        }
        if (!mockMode && !serialAvailable && !btServicePresent) {
            reportServiceUnavailable();
            return;
        }
        String name = pairedNames.get(index);
        String forgottenMac = pairedAddrs.get(index);
        if (!mockMode && serialAvailable) {
            sendAt("AT#CV" + (index + 1));
        }
        if (forgottenMac != null && forgottenMac.length() == 12 && forgottenMac.equalsIgnoreCase(preferredMac)) {
            preferredMac = "";
            prefs.edit().putString(PREF_PREFERRED_MAC, "").apply();
        }
        boolean wasActive = index == activePairedIdx;
        pairedNames.remove(index);
        pairedAddrs.remove(index);
        if (pairedNames.isEmpty()) {
            activePairedIdx = 0;
            activeAddr = "";
            mockConnectToken++;
            hfpLinked = false;
            a2dpLinked = false;
            avrcpLinked = false;
            setDisconnectedState();
            setToast("Forgot " + name);
            notifyState();
            return;
        }
        if (index < activePairedIdx) {
            activePairedIdx--;
        } else if (activePairedIdx >= pairedNames.size()) {
            activePairedIdx = pairedNames.size() - 1;
        }
        activeAddr = pairedAddrs.get(activePairedIdx);
        setToast("Forgot " + name);
        if (wasActive) {
            if (mockMode) {
                mockConnect(activePairedIdx, true);
            } else {
                setDisconnectedState();
                if (serialAvailable && activeAddr.length() == 12) {
                    sendAt("AT#MI" + activeAddr);
                }
                notifyState();
            }
        } else {
            notifyState();
        }
    }

    public synchronized void nextTrack() {
        if (mockMode) {
            mockTrackIdx = (mockTrackIdx + 1) % MOCK_TRACK_TITLES.length;
            setPlayingState(true);
            applyMockTrack();
            notifyState();
            return;
        }
        setPlayingState(true);
        if (serialAvailable) {
            sendAt("AT#MD");
        } else {
            sendNwdMediaCommand(2);
        }
        notifyState();
    }

    public synchronized void previousTrack() {
        if (mockMode) {
            mockTrackIdx = (mockTrackIdx - 1 + MOCK_TRACK_TITLES.length) % MOCK_TRACK_TITLES.length;
            setPlayingState(true);
            applyMockTrack();
            notifyState();
            return;
        }
        setPlayingState(true);
        if (serialAvailable) {
            sendAt("AT#ME");
        } else {
            sendNwdMediaCommand(3);
        }
        notifyState();
    }

    public synchronized void playPause() {
        if (mockMode) {
            setPlayingState(!isPlaying);
            statusToast = isPlaying ? "Playing" : "Paused";
            notifyState();
            return;
        }
        boolean targetPlay = !isPlaying;
        setPlayingState(targetPlay);
        if (serialAvailable) {
            sendAt(targetPlay ? "AT#MA" : "AT#MJ");
        } else {
            sendNwdMediaCommand(targetPlay ? 0 : 1);
        }
        notifyState();
    }

    public synchronized void play() {
        if (mockMode) {
            setPlayingState(true);
            notifyState();
            return;
        }
        setPlayingState(true);
        if (serialAvailable) {
            sendAt("AT#MA");
        } else {
            sendNwdMediaCommand(0);
        }
        notifyState();
    }

    /** Sends one Play/Resume command on ACC wake only when Bluetooth is connected. */
    public synchronized boolean resumeForAccWake() {
        if (btState != BT_CONNECTED || isPlaying) {
            return false;
        }
        play();
        return true;
    }

    public synchronized void pause() {
        if (mockMode) {
            setPlayingState(false);
            notifyState();
            return;
        }
        setPlayingState(false);
        if (serialAvailable) {
            sendAt("AT#MJ");
        } else {
            sendNwdMediaCommand(1);
        }
        notifyState();
    }

    public synchronized void voiceDial() {
        if (mockMode) {
            statusToast = "Voice dial";
            notifyState();
            return;
        }
        if (serialAvailable) {
            sendAt("AT#CI");
        }
        context.sendBroadcast(new Intent(ACTION_BT_VOICE_DIAL));
    }

    public synchronized void answerCall() {
        if (!hasCommandTransport()) {
            reportServiceUnavailable();
            return;
        }
        if (mockMode) {
            enterActiveCall(callCaller);
        } else if (serialAvailable) {
            sendAt("AT#CE");
        } else {
            sendHfpOperation(2);
        }
        statusToast = "Call answered";
        notifyState();
    }

    public synchronized void hangUpCall() {
        if (!hasCommandTransport()) {
            reportServiceUnavailable();
            return;
        }
        if (mockMode) {
            clearCallState();
        } else if (serialAvailable) {
            sendAt("AT#CG");
        } else {
            sendHfpOperation(3);
        }
        statusToast = "Call ended";
        notifyState();
    }

    public synchronized void toggleCallMute() {
        if (!hasCommandTransport()) {
            reportServiceUnavailable();
            return;
        }
        if (mockMode) {
            callMuted = !callMuted;
            applyMicMute(callMuted);
            statusToast = callMuted ? "Call muted" : "Call unmuted";
            notifyState();
            return;
        }
        if (!serialAvailable) {
            if (audioManager == null) {
                statusToast = "Call mute unavailable";
                notifyState();
                return;
            }
            try {
                audioManager.setMicrophoneMute(!callMuted);
                callMuted = audioManager.isMicrophoneMute();
            } catch (Exception e) {
                Log.w(TAG, "setMicrophoneMute failed: " + e.getMessage());
                statusToast = "Call mute unavailable";
                notifyState();
                return;
            }
            statusToast = callMuted ? "Call muted" : "Call unmuted";
            notifyState();
            return;
        }
        callMuted = !callMuted;
        applyMicMute(callMuted);
        sendAt(callMuted ? "AT#CM0" : "AT#CM1");
        statusToast = callMuted ? "Call muted" : "Call unmuted";
        notifyState();
    }


    public synchronized void pairDevice(String rawMac) {
        String mac = normalizeMac(rawMac);
        if (mac.length() != 12) {
            statusToast = "Invalid device address";
            notifyState();
            return;
        }
        if (mockMode) {
            if (pairedAddrs.contains(mac)) {
                statusToast = "Device already paired";
                notifyState();
                return;
            }
            if (pairedNames.size() >= MAX_PAIRED) {
                statusToast = "Pairing list full";
                notifyState();
                return;
            }
            String name = discoveredNameForMac(mac);
            if (name.length() == 0) name = "Paired Phone";
            pairedNames.add(name);
            pairedAddrs.add(mac);
            removeDiscovered(mac);
            statusToast = "Paired " + name;
            notifyState();
            return;
        }
        if (!serialAvailable) {
            reportSerialUnavailable();
            return;
        }
        sendAt("AT#DB" + mac);
        statusToast = "Pairing with device";
        notifyState();
    }

    public synchronized void setDeviceName(String name) {
        String clean = cleanDeviceName(name);
        if (clean.length() == 0) {
            statusToast = "Name must be 1 to 32 characters";
            notifyState();
            return;
        }
        if (mockMode) {
            btDeviceName = clean;
            prefs.edit().putString(PREF_DEVICE_NAME, clean).apply();
            statusToast = "Bluetooth name saved";
            notifyState();
            return;
        }
        if (btFeatureAvailable && invokeBtFeature("setLocalDeviceName", new Class<?>[]{String.class}, clean)) {
            btDeviceName = clean;
            prefs.edit().putString(PREF_DEVICE_NAME, clean).apply();
            statusToast = "Bluetooth name saved";
            notifyState();
            return;
        }
        if (serialAvailable) {
            sendAt("AT#MM" + clean);
            btDeviceName = clean;
            prefs.edit().putString(PREF_DEVICE_NAME, clean).apply();
            statusToast = "Bluetooth name saved";
            notifyState();
            return;
        }
        if (btServicePresent) {
            statusToast = "Bluetooth name write unavailable";
        } else {
            statusToast = "Bluetooth service unavailable";
        }
        notifyState();
    }

    public synchronized void setPin(String pin) {
        String clean = pin == null ? "" : pin.trim();
        if (!isValidPin(clean)) {
            statusToast = "PIN must be 4 to 8 digits";
            notifyState();
            return;
        }
        if (mockMode) {
            btPin = clean;
            statusToast = "Pairing PIN updated";
            notifyState();
            return;
        }
        if (btFeatureAvailable && invokeBtFeature("setPinCode", new Class<?>[]{String.class}, clean)) {
            btPin = clean;
            statusToast = "Pairing PIN updated";
            notifyState();
            return;
        }
        if (serialAvailable) {
            sendAt("AT#MN" + clean);
            btPin = clean;
            statusToast = "Pairing PIN updated";
            notifyState();
            return;
        }
        if (btServicePresent) {
            statusToast = "Pairing PIN write unavailable";
        } else {
            statusToast = "Bluetooth service unavailable";
        }
        notifyState();
    }

    public synchronized void setPreferredMac(String rawMac) {
        if (rawMac == null || rawMac.trim().length() == 0) {
            preferredMac = "";
            prefs.edit().putString(PREF_PREFERRED_MAC, "").apply();
            statusToast = "Preferred phone cleared";
            notifyState();
            return;
        }
        String mac = normalizeMac(rawMac);
        if (mac.length() != 12) {
            statusToast = "Invalid device address";
            notifyState();
            return;
        }
        preferredMac = mac;
        prefs.edit().putString(PREF_PREFERRED_MAC, mac).apply();
        statusToast = "Preferred phone updated";
        notifyState();
    }

    public synchronized void sendDtmf(String ch) {
        if (ch == null || ch.length() != 1) return;
        char c = ch.charAt(0);
        if (!((c >= '0' && c <= '9') || c == '*' || c == '#')) return;
        if (mockMode) return;
        if (!serialAvailable) {
            reportSerialUnavailable();
            return;
        }
        sendAt("AT#CX" + ch);
    }

    public synchronized void redial() {
        if (mockMode) {
            statusToast = "Redialing last call";
            notifyState();
            return;
        }
        if (!serialAvailable) {
            reportSerialUnavailable();
            return;
        }
        sendAt("AT#CH");
        statusToast = "Redialing last call";
        notifyState();
    }

    public synchronized void toggleAudioRoute() {
        if (mockMode) {
            callAudioOnPhone = !callAudioOnPhone;
            statusToast = callAudioOnPhone ? "Call audio on phone" : "Call audio on car";
            notifyState();
            return;
        }
        if (serialAvailable) {
            sendAt("AT#CO");
            statusToast = "Switching call audio";
            notifyState();
            return;
        }
        statusToast = "Requires serial BT control";
        notifyState();
    }

    public synchronized void setPower(boolean on) {
        if (mockMode) {
            btEnabled = on;
            if (!on) {
                mockScanToken++;
                scanSessionToken++;
                scanning = false;
                cancelReconnect();
                hfpLinked = false;
                a2dpLinked = false;
                avrcpLinked = false;
                setDisconnectedState();
            }
            statusToast = on ? "Bluetooth on" : "Bluetooth off";
            notifyState();
            return;
        }
        if (serialAvailable) {
            sendAt(on ? "AT#P1" : "AT#P0");
            btEnabled = on;
            if (!on) {
                mockScanToken++;
                scanSessionToken++;
                scanning = false;
                cancelReconnect();
                hfpLinked = false;
                a2dpLinked = false;
                avrcpLinked = false;
                setDisconnectedState();
            }
            statusToast = on ? "Bluetooth on" : "Bluetooth off";
            notifyState();
            return;
        }
        if (bluetoothAdapter != null) {
            try {
                boolean ok = on ? bluetoothAdapter.enable() : bluetoothAdapter.disable();
                if (ok) {
                    btEnabled = on;
                    if (!on) {
                        scanSessionToken++;
                        scanning = false;
                        cancelReconnect();
                        hfpLinked = false;
                        a2dpLinked = false;
                        avrcpLinked = false;
                        setDisconnectedState();
                    }
                    statusToast = on ? "Bluetooth on" : "Bluetooth off";
                    notifyState();
                    return;
                }
            } catch (Throwable t) {
                Log.w(TAG, "BluetoothAdapter power toggle failed: " + t.getMessage());
            }
        }
        if (btFeatureAvailable) {
            boolean ok = invokeBtFeature(on ? "startBlueTooth_BC" : "stopBlueTooth_BC", new Class<?>[0]);
            if (ok) {
                btEnabled = on;
                if (!on) {
                    scanSessionToken++;
                    scanning = false;
                    cancelReconnect();
                    hfpLinked = false;
                    a2dpLinked = false;
                    avrcpLinked = false;
                    setDisconnectedState();
                }
                statusToast = on ? "Bluetooth on" : "Bluetooth off";
                notifyState();
                return;
            }
        }
        reportSerialUnavailable();
    }

    public synchronized void toggleAutoAnswer() {
        if (mockMode || serialAvailable) {
            autoAnswer = !autoAnswer;
            prefs.edit().putBoolean(PREF_AUTO_ANSWER, autoAnswer).apply();
            if (serialAvailable && !mockMode) {
                sendAt(autoAnswer ? "AT#MP1" : "AT#MP0");
            }
            statusToast = autoAnswer ? "Auto-answer on" : "Auto-answer off";
            notifyState();
            return;
        }
        reportSerialUnavailable();
    }

    public synchronized void resetModule() {
        if (mockMode) {
            statusToast = "Bluetooth module reset";
            notifyState();
            return;
        }
        if (serialAvailable) {
            sendAt("AT#CZ");
            statusToast = "Bluetooth module reset";
            notifyState();
            return;
        }
        if (btServicePresent) {
            Intent intent = new Intent(ACTION_BT_POWER_RESET);
            intent.setPackage(BC03_PACKAGE);
            context.sendBroadcast(intent);
            statusToast = "Bluetooth module reset";
            notifyState();
            return;
        }
        reportServiceUnavailable();
    }

    public synchronized void startScan() {
        if (scanning) return;
        final int scanToken = ++scanSessionToken;
        if (mockMode) {
            discoveredNames.clear();
            discoveredAddrs.clear();
            rememberDiscoveredInternal("Pixel 8", "3C5A37001122");
            rememberDiscoveredInternal("Galaxy S24", "B827EB445566");
            rememberDiscoveredInternal("Sofía’s iPhone", "A4C361998877");
            scanning = true;
            statusToast = "Scanning for devices";
            notifyState();
            final int token = ++mockScanToken;
            mainHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    synchronized (BluetoothBridge.this) {
                        if (released || !mockMode || token != mockScanToken) return;
                        if (scanning) {
                            scanning = false;
                            notifyState();
                        }
                    }
                }
            }, 4000L);
            return;
        }
        if (serialAvailable) {
            discoveredNames.clear();
            discoveredAddrs.clear();
            scanning = true;
            sendAt("AT#SD");
            statusToast = "Scanning for devices";
            notifyState();
            mainHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    synchronized (BluetoothBridge.this) {
                        if (released || mockMode || scanToken != scanSessionToken) return;
                        if (scanning && serialAvailable) {
                            sendAt("AT#ST");
                            scanning = false;
                            notifyState();
                        }
                    }
                }
            }, 30000L);
            return;
        }
        if (bluetoothAdapter != null && isAdapterEnabledSafe()) {
            try {
                discoveredNames.clear();
                discoveredAddrs.clear();
                boolean ok = bluetoothAdapter.startDiscovery();
                if (ok) {
                    androidDiscoveryActive = true;
                    scanning = true;
                    statusToast = "Scanning for devices";
                    notifyState();
                    return;
                }
            } catch (Throwable t) {
                Log.w(TAG, "BluetoothAdapter discovery failed: " + t.getMessage());
            }
        }
        reportSerialUnavailable();
    }

    public synchronized void stopScan() {
        scanSessionToken++;
        if (mockMode) {
            mockScanToken++;
            if (scanning) {
                scanning = false;
                notifyState();
            }
            return;
        }
        if (serialAvailable) {
            if (scanning) {
                sendAt("AT#ST");
                scanning = false;
                notifyState();
            }
            return;
        }
        if (bluetoothAdapter != null && androidDiscoveryActive) {
            try {
                bluetoothAdapter.cancelDiscovery();
            } catch (Throwable ignored) {
            }
        }
        if (scanning || androidDiscoveryActive) {
            androidDiscoveryActive = false;
            scanning = false;
            notifyState();
        }
    }

    private synchronized String discoveredNameForMac(String mac) {
        for (int i = 0; i < discoveredAddrs.size(); i++) {
            if (discoveredAddrs.get(i).equalsIgnoreCase(mac)) {
                return discoveredNames.get(i);
            }
        }
        return "";
    }

    private synchronized void removeDiscovered(String mac) {
        for (int i = discoveredAddrs.size() - 1; i >= 0; i--) {
            if (discoveredAddrs.get(i).equalsIgnoreCase(mac)) {
                discoveredAddrs.remove(i);
                discoveredNames.remove(i);
            }
        }
    }

    private synchronized boolean rememberDiscovered(String name, String rawAddr) {
        String mac = normalizeMac(rawAddr);
        if (mac.length() != 12) return false;
        String clean = name == null ? "" : name.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim();
        if (clean.length() == 0) clean = mac;
        if (clean.length() > 32) clean = clean.substring(0, 32);
        for (int i = 0; i < discoveredAddrs.size(); i++) {
            if (discoveredAddrs.get(i).equals(mac)) {
                boolean changed = !discoveredNames.get(i).equals(clean);
                discoveredNames.set(i, clean);
                return changed;
            }
        }
        if (discoveredAddrs.size() >= MAX_DISCOVERED) return false;
        discoveredAddrs.add(mac);
        discoveredNames.add(clean);
        return true;
    }

    private void rememberDiscoveredInternal(String name, String rawAddr) {
        rememberDiscovered(name, rawAddr);
    }

    // ---------------------------------------------------------------- real path

    private void startSerialThreads() {
        serialWriterThread = new Thread(new Runnable() {
            @Override
            public void run() {
                serialWriterLoop();
            }
        }, "goc-serial-writer");
        serialWriterThread.setDaemon(true);
        serialWriterThread.start();
    }

    private void serialWriterLoop() {
        FileInputStream in = null;
        FileOutputStream out = null;
        try {
            File dev = new File(GOC_SERIAL);
            in = new FileInputStream(dev);
            out = new FileOutputStream(dev);
            serialIn = in;
            serialOut = out;
            updateSerialAvailable(true);
            startSerialReader(in);
        } catch (Exception e) {
            Log.w(TAG, "GOC serial unavailable, using broadcasts: " + e.getMessage());
            updateSerialAvailable(false);
            closeQuietly(in);
            closeQuietly(out);
            return;
        }

        try {
            while (!released) {
                String cmd = writeQueue.poll(500L, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (cmd == null) continue;
                byte[] bytes = (cmd + "\r\n").getBytes(StandardCharsets.UTF_8);
                out.write(bytes);
                out.flush();
            }
        } catch (Exception e) {
            if (!released) {
                Log.w(TAG, "GOC serial write failed: " + e.getMessage());
                updateSerialAvailable(false);
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        scheduleReconnect(RECONNECT_BASE_MS);
                    }
                });
            }
        } finally {
            updateSerialAvailable(false);
            closeQuietly(out);
            closeQuietly(serialIn);
        }
    }

    private void startSerialReader(final InputStream in) {
        serialReaderThread = new Thread(new Runnable() {
            @Override
            public void run() {
                serialReaderLoop(in);
            }
        }, "goc-serial-reader");
        serialReaderThread.setDaemon(true);
        serialReaderThread.start();
    }

    private void serialReaderLoop(InputStream in) {
        byte[] buf = new byte[256];
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        try {
            while (!released) {
                int n = in.read(buf);
                if (n < 0) break;
                for (int i = 0; i < n; i++) {
                    byte b = buf[i];
                    if (b == '\n') {
                        byte[] raw = line.toByteArray();
                        line.reset();
                        int start = 0;
                        int len = raw.length;
                        while (start < len && raw[start] == '\r') start++;
                        if (len > start && raw[len - 1] == '\r') len--;
                        if (len > start) {
                            final byte[] frame = new byte[len - start];
                            System.arraycopy(raw, start, frame, 0, len - start);
                            mainHandler.post(new Runnable() {
                                @Override
                                public void run() {
                                    if (!released) handleSerialFrame(frame);
                                }
                            });
                        }
                    } else if (line.size() < 2048) {
                        line.write(b);
                    } else {
                        line.reset();
                    }
                }
            }
        } catch (Exception e) {
            if (!released) {
                Log.w(TAG, "GOC serial read failed: " + e.getMessage());
            }
        } finally {
            updateSerialAvailable(false);
        }
    }

    private void updateSerialAvailable(boolean available) {
        boolean changed;
        synchronized (this) {
            changed = serialAvailable != available;
            serialAvailable = available;
        }
        if (changed) {
            postNotifyState();
        }
    }

    private void sendAt(String command) {
        if (!serialEnabled || released) return;
        if (writeQueue.size() >= 60) writeQueue.poll();
        writeQueue.offer(command);
    }

    private void reconnectViaBroadcast() {
        try {
            Intent intent = new Intent(ACTION_BT_START_SERVICE);
            intent.setPackage(BC03_PACKAGE);
            context.startService(intent);
        } catch (Exception e) {
            Log.w(TAG, "Unable to start BC03 service: " + e.getMessage());
        }
        broadcastQueryId3();
    }

    private void broadcastQueryId3() {
        Intent intent = new Intent(ACTION_QUERY_A2DP_ID3);
        intent.setPackage(BC03_PACKAGE);
        context.sendBroadcast(intent);
    }

    private void sendNwdMediaCommand(int command) {
        Intent intent = new Intent(ACTION_A2DP_CONTROL);
        intent.putExtra("extra_command", command);
        context.sendBroadcast(intent);
    }

    private void sendHfpOperation(int operation) {
        Intent intent = new Intent(ACTION_HFP_OPERATION);
        intent.setPackage(BC03_PACKAGE);
        intent.putExtra("extra_hfp_operation", operation);
        context.sendBroadcast(intent);
    }

    private synchronized void handleBroadcast(Intent intent) {
        if (released) return;
        String action = intent.getAction();
        if (Intent.ACTION_SCREEN_ON.equals(action)) {
            manualDisconnect = false;
            if (autoReconnect && !isConnected() && !pairedNames.isEmpty()) {
                scheduleReconnect(400L);
            }
            return;
        }
        if (ACTION_BT_DEVICE_FOUND.equals(action)) {
            String name = safeExtra(intent, "extra_bt_device_name");
            String addr = safeExtra(intent, "extra_bt_device_address");
            if (rememberDiscovered(name, addr)) {
                notifyState();
            }
            return;
        }
        if (BluetoothDevice.ACTION_FOUND.equals(action)) {
            try {
                BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (device != null) {
                    String name = device.getName();
                    String addr = device.getAddress();
                    if (rememberDiscovered(name, addr)) {
                        notifyState();
                    }
                }
            } catch (Throwable ignored) {
            }
            return;
        }
        if (ACTION_BT_DISCOVER_START.equals(action) || BluetoothAdapter.ACTION_DISCOVERY_STARTED.equals(action)) {
            if (!scanning) {
                scanning = true;
                notifyState();
            }
            return;
        }
        if (ACTION_BT_DISCOVER_FINISH.equals(action) || BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(action)) {
            androidDiscoveryActive = false;
            if (scanning) {
                scanning = false;
                notifyState();
            }
            return;
        }
        if (ACTION_BT_VOICE_AT_CAR.equals(action)) {
            if (callAudioOnPhone) {
                callAudioOnPhone = false;
                notifyState();
            }
            return;
        }
        if (ACTION_BT_VOICE_AT_PHONE.equals(action)) {
            if (!callAudioOnPhone) {
                callAudioOnPhone = true;
                notifyState();
            }
            return;
        }
        if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
            int adapterState = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1);
            boolean changed = false;
            if (adapterState == BluetoothAdapter.STATE_ON && !btEnabled) {
                btEnabled = true;
                changed = true;
            } else if (adapterState == BluetoothAdapter.STATE_OFF) {
                if (btEnabled) {
                    btEnabled = false;
                    changed = true;
                }
                if (scanning) {
                    scanning = false;
                    changed = true;
                }
                androidDiscoveryActive = false;
            }
            if (changed) notifyState();
            return;
        }
        if (ACTION_BT_STATE_CHANGE.equals(action)) {
            int state = intent.getIntExtra("extra_bt_state", -1);
            if (state == 3) {
                // State 3 means the Bluetooth module is open/idle, not HFP connected.
                if (!hfpLinked && !a2dpLinked && !avrcpLinked && btState != BT_PAIRING) {
                    if (btState == BT_CONNECTED) {
                        setDisconnectedState();
                        notifyState();
                    } else if (btState == BT_CONNECTING) {
                        setBtState(BT_DISCONNECTED);
                        notifyState();
                    }
                    if (autoReconnect && !manualDisconnect && !pairedNames.isEmpty()) {
                        scheduleReconnect(500L);
                    }
                }
            } else if (state == 0) {
                hfpLinked = false;
                a2dpLinked = false;
                avrcpLinked = false;
                setDisconnectedState();
                notifyState();
            } else if (state == 1 || state == 2) {
                if (btState == BT_DISCONNECTED && state == 2) {
                    setBtState(BT_CONNECTING);
                    notifyState();
                }
            }
            return;
        }
        if (ACTION_BT_CONNECTION_CHANGE.equals(action)) {
            int event = intent.getIntExtra("extra_bt_connection_event", -1);
            String address = safeExtra(intent, "extra_bt_device_address");
            String name = safeExtra(intent, "extra_bt_device_name");
            if (event == 1) {
                if (address.length() == 12) activeAddr = address;
                if (name.length() > 0) btDevice = name;
                rememberPaired(name, address);
                hfpLinked = true;
                a2dpLinked = true;
                avrcpLinked = true;
                cancelReconnect();
                setBtState(BT_CONNECTED);
                notifyState();
            } else if (event == 0) {
                hfpLinked = false;
                a2dpLinked = false;
                avrcpLinked = false;
                setDisconnectedState();
                notifyState();
                scheduleReconnect(RECONNECT_BASE_MS);
            }
            return;
        }
        if (ACTION_BT_HFP_ESTABLISHED.equals(action)) {
            hfpLinked = true;
            onLinkEstablished();
            return;
        }
        if (ACTION_BT_HFP_RELEASE.equals(action)) {
            hfpLinked = false;
            onLinkReleased();
            return;
        }
        if (ACTION_A2DP_ESTABLISHED.equals(action)) {
            a2dpLinked = true;
            onLinkEstablished();
            return;
        }
        if (ACTION_A2DP_RELEASE.equals(action)) {
            a2dpLinked = false;
            setPlayingState(false);
            onLinkReleased();
            return;
        }
        if (ACTION_AVRCP_ESTABLISHED.equals(action)) {
            avrcpLinked = true;
            onLinkEstablished();
            return;
        }
        if (ACTION_AVRCP_RELEASE.equals(action)) {
            avrcpLinked = false;
            onLinkReleased();
            return;
        }
        if (ACTION_AVRCP_MUSIC_ID3.equals(action)) {
            String title = intent.getStringExtra("extra_avrcp_id3_title");
            String artist = intent.getStringExtra("extra_avrcp_id3_artist");
            boolean changed = false;
            if (title != null && !title.equals(trackTitle)) {
                trackTitle = title;
                changed = true;
            }
            if (artist != null && !artist.equals(trackArtist)) {
                trackArtist = artist;
                changed = true;
            }
            if (changed) {
                resetTrackProgress(0);
            }
            notifyState();
            return;
        }
        if (ACTION_BT_MUSIC_PLAY.equals(action)) {
            setPlayingState(true);
            notifyState();
            return;
        }
        if (ACTION_BT_MUSIC_PAUSE.equals(action)) {
            setPlayingState(false);
            notifyState();
            return;
        }
        if (ACTION_BT_INCOMING_CALL.equals(action)) {
            enterIncomingCall(callCaller);
            notifyState();
            return;
        }
        if (ACTION_BT_INCOMING_NUMBER.equals(action)) {
            String name = safeExtra(intent, "extra_phone_name").trim();
            String num = safeExtra(intent, "extra_phone_number").trim();
            String caller = name.length() > 0 ? name : num;
            if (callState == CALL_NONE) {
                enterIncomingCall(caller);
            } else if (caller.length() > 0) {
                callCaller = caller;
            }
            notifyState();
            return;
        }
        if (ACTION_BT_INCOMING_NAME.equals(action)) {
            String name = safeExtra(intent, "extra_phone_name").trim();
            if (name.length() > 0) {
                callCaller = name;
            }
            notifyState();
            return;
        }
        if (ACTION_BT_OUTGOING_CALL.equals(action)) {
            enterActiveCall(callCaller);
            notifyState();
            return;
        }
        if (ACTION_BT_OUTGOING_NUMBER.equals(action)) {
            String name = safeExtra(intent, "extra_phone_name").trim();
            String num = safeExtra(intent, "extra_phone_number").trim();
            String caller = name.length() > 0 ? name : num;
            if (caller.length() > 0) {
                callCaller = caller;
            }
            if (callState == CALL_NONE) {
                enterActiveCall(caller);
            }
            notifyState();
            return;
        }
        if (ACTION_BT_OUTGOING_NAME.equals(action)) {
            String name = safeExtra(intent, "extra_phone_name").trim();
            if (name.length() > 0) {
                callCaller = name;
            }
            notifyState();
            return;
        }
        if (ACTION_BT_BEGIN_CALL_ONLINE.equals(action)) {
            enterActiveCall(callCaller);
            notifyState();
            return;
        }
        if (ACTION_BT_END_CALL.equals(action)) {
            clearCallState();
            notifyState();
            return;
        }
        if (ACTION_BT_CONNECTING.equals(action) || ACTION_BT_MUSIC_CONNECTING.equals(action)) {
            if (btState == BT_DISCONNECTED) {
                setBtState(BT_CONNECTING);
                notifyState();
            }
            return;
        }
        if (ACTION_GET_PAIR_DEVICE_RECORD.equals(action)) {
            Object device = intent.getParcelableExtra("extra_pair_device");
            if (device != null) {
                String name = invokeStringGetter(device, "getName", "getDeviceName");
                String address = invokeStringGetter(device, "getAddress", "getMacAddress");
                rememberPaired(name, address);
                notifyState();
            }
            return;
        }
        if (ACTION_MCU_STATE_CHANGE.equals(action)) {
            int mcuState = intent.getByteExtra("extra_mcu_state", (byte) -1);
            if (mcuState == 1) {
                manualDisconnect = false;
                if (autoReconnect && !isConnected() && !pairedNames.isEmpty()) {
                    scheduleReconnect(1500L);
                }
            } else if (mcuState == 0 || mcuState == 3) {
                cancelReconnect();
                hfpLinked = false;
                a2dpLinked = false;
                avrcpLinked = false;
                setDisconnectedState();
                notifyState();
            }
        }
    }

    private void onLinkEstablished() {
        if (btState < BT_CONNECTED) {
            setBtState(BT_CONNECTED);
        }
        cancelReconnect();
        notifyState();
    }

    private void onLinkReleased() {
        if (!hfpLinked && !a2dpLinked && !avrcpLinked) {
            setDisconnectedState();
            notifyState();
            scheduleReconnect(RECONNECT_BASE_MS);
        } else if (btState == BT_DISCONNECTED) {
            setBtState(BT_CONNECTED);
            notifyState();
        }
    }

    private static String safeExtra(Intent intent, String key) {
        String value = intent.getStringExtra(key);
        return value == null ? "" : value;
    }

    private static String invokeStringGetter(Object obj, String... names) {
        for (String name : names) {
            try {
                Method m = obj.getClass().getMethod(name);
                Object result = m.invoke(obj);
                if (result instanceof String) return (String) result;
            } catch (Exception ignored) {
            }
        }
        return "";
    }

    private synchronized void rememberPaired(String name, String address) {
        String mac = normalizeMac(address);
        if (mac.length() != 12 || name == null || name.length() == 0) return;
        for (int i = 0; i < pairedAddrs.size(); i++) {
            if (pairedAddrs.get(i).equalsIgnoreCase(mac)) {
                pairedNames.set(i, name);
                if (pairedNames.get(i).equals(btDevice) || activeAddr.equalsIgnoreCase(mac)) {
                    activePairedIdx = i;
                    activeAddr = mac;
                }
                return;
            }
        }
        if (pairedNames.size() >= MAX_PAIRED) return;
        pairedNames.add(name);
        pairedAddrs.add(mac);
        if (activeAddr.length() == 12 && activeAddr.equalsIgnoreCase(mac)) {
            activePairedIdx = pairedNames.size() - 1;
        }
    }

    private String reconnectAddress() {
        if (activeAddr.length() == 12) return activeAddr;
        if (preferredMac.length() == 12) return preferredMac;
        return "";
    }

    private synchronized void handleSerialFrame(byte[] raw) {
        if (raw.length < 2) return;
        String op = new String(raw, 0, 2, StandardCharsets.UTF_8);
        if ("MI".equals(op)) {
            handleMetadata(raw);
            return;
        }
        if ("MQ".equals(op)) {
            handleProgress(raw);
            return;
        }
        String rest = new String(raw, 2, raw.length - 2, StandardCharsets.UTF_8).trim();
        if ("MC".equals(op)) {
            callAudioOnPhone = false;
            notifyState();
            return;
        }
        if ("MD".equals(op)) {
            callAudioOnPhone = true;
            notifyState();
            return;
        }
        if ("MM".equals(op)) {
            String name = rest.trim();
            if (name.length() > 0 && name.length() <= 32 && !name.equals(btDeviceName)) {
                btDeviceName = name;
                prefs.edit().putString(PREF_DEVICE_NAME, name).apply();
                notifyState();
            }
            return;
        }
        if ("MN".equals(op)) {
            String pin = rest.trim();
            if (isValidPin(pin) && !pin.equals(btPin)) {
                btPin = pin;
                notifyState();
            }
            return;
        }
        if ("MF".equals(op)) {
            if (rest.length() >= 2) {
                boolean next = rest.charAt(1) == '1';
                if (autoAnswer != next) {
                    autoAnswer = next;
                    prefs.edit().putBoolean(PREF_AUTO_ANSWER, next).apply();
                    notifyState();
                }
            }
            return;
        }
        if ("MG".equals(op)) {
            int n = parseLeadingInt(rest);
            hfpLinked = n >= 3;
            int mapped = n == 1 ? BT_DISCONNECTED : (n == 2 ? BT_CONNECTING : BT_CONNECTED);
            if (n == 5) {
                enterIncomingCall(callCaller);
            } else if (n == 4 || n == 6) {
                enterActiveCall(callCaller);
            } else {
                clearCallState();
            }
            applyLinkState(mapped);
            notifyState();
            return;
        }
        if ("ID".equals(op)) {
            enterIncomingCall(rest);
            notifyState();
            return;
        }
        if ("IQ".equals(op)) {
            if (rest.length() > 0) {
                callCaller = rest;
            }
            notifyState();
            return;
        }
        if ("IC".equals(op)) {
            enterActiveCall(rest.length() > 0 ? rest : callCaller);
            notifyState();
            return;
        }
        if ("IR".equals(op)) {
            if (rest.length() > 0) {
                callCaller = rest;
            }
            notifyState();
            return;
        }
        if ("IG".equals(op)) {
            enterActiveCall(rest.length() > 0 ? rest : callCaller);
            notifyState();
            return;
        }
        if ("IF".equals(op)) {
            clearCallState();
            notifyState();
            return;
        }
        if ("MU".equals(op)) {
            int n = parseLeadingInt(rest);
            a2dpLinked = n >= 3;
            int mapped = n == 1 ? BT_DISCONNECTED : (n == 2 ? BT_CONNECTING : BT_CONNECTED);
            applyLinkState(mapped);
            if (n == 4) {
                setPlayingState(true);
                notifyState();
            }
            return;
        }
        if ("ML".equals(op)) {
            int n = parseLeadingInt(rest);
            avrcpLinked = n >= 3;
            if (n == 2 && btState == BT_DISCONNECTED) {
                setBtState(BT_CONNECTING);
                notifyState();
            }
            return;
        }
        if ("MA".equals(op)) {
            a2dpLinked = true;
            onLinkEstablished();
            return;
        }
        if ("MB".equals(op)) {
            a2dpLinked = true;
            setPlayingState(true);
            onLinkEstablished();
            return;
        }
        if ("MY".equals(op)) {
            a2dpLinked = false;
            setPlayingState(false);
            onLinkReleased();
            return;
        }
        if ("IB".equals(op)) {
            hfpLinked = true;
            onLinkEstablished();
            return;
        }
        if ("IA".equals(op)) {
            hfpLinked = false;
            clearCallState();
            onLinkReleased();
            return;
        }
        if ("IV".equals(op)) {
            if (btState == BT_DISCONNECTED) {
                setBtState(BT_CONNECTING);
                notifyState();
            }
            return;
        }
        if ("AD".equals(op)) {
            if (rest.length() >= 12) {
                activeAddr = rest.substring(0, 12);
                for (int i = 0; i < pairedAddrs.size(); i++) {
                    if (pairedAddrs.get(i).equalsIgnoreCase(activeAddr)) {
                        activePairedIdx = i;
                        btDevice = pairedNames.get(i);
                        break;
                    }
                }
                notifyState();
            }
            return;
        }
        if ("MX".equals(op)) {
            handleMxFrame(rest);
            return;
        }
        if ("II".equals(op)) {
            statusToast = "Pairing mode active";
            notifyState();
            return;
        }
        if ("IJ".equals(op)) {
            if ("1".equals(rest)) {
                statusToast = "Pairing complete";
                sendAt("AT#MX");
            } else {
                statusToast = "Pairing cancelled";
            }
            finishPairingState();
            return;
        }
        if ("IX".equals(op)) {
            if (rest.length() > 12) {
                String addr = rest.substring(0, 12);
                String name = rest.substring(12).trim();
                if (rememberDiscovered(name, addr)) {
                    notifyState();
                }
            } else if (rest.length() == 12) {
                if (rememberDiscovered("", rest)) {
                    notifyState();
                }
            }
            return;
        }
        if ("IY".equals(op)) {
            if (scanning) {
                scanning = false;
                notifyState();
            }
            return;
        }
        if ("IS".equals(op)) {
            sendAt("AT#CY");
            sendAt("AT#MV");
            return;
        }
    }

    private void handleMetadata(byte[] raw) {
        int start = 2;
        int sep = -1;
        for (int i = start; i < raw.length; i++) {
            if ((raw[i] & 0xFF) == 0xFF) {
                sep = i;
                break;
            }
        }
        String title;
        String artist;
        if (sep >= 0) {
            title = new String(raw, start, sep - start, StandardCharsets.UTF_8).trim();
            artist = new String(raw, sep + 1, raw.length - sep - 1, StandardCharsets.UTF_8).trim();
        } else {
            title = new String(raw, start, raw.length - start, StandardCharsets.UTF_8).trim();
            artist = "";
        }
        boolean changed = !title.equals(trackTitle) || !artist.equals(trackArtist);
        trackTitle = title;
        trackArtist = artist;
        if (changed) {
            resetTrackProgress(0);
        }
        notifyState();
    }

    private void handleProgress(byte[] raw) {
        int start = 2;
        int sep1 = -1;
        int sep2 = -1;
        for (int i = start; i < raw.length; i++) {
            if ((raw[i] & 0xFF) == 0xFF) {
                if (sep1 < 0) {
                    sep1 = i;
                } else {
                    sep2 = i;
                    break;
                }
            }
        }
        if (sep1 < 0) return;
        String totalStr = new String(raw, start, sep1 - start, StandardCharsets.UTF_8).trim();
        int curEnd = sep2 >= 0 ? sep2 : raw.length;
        String curStr = new String(raw, sep1 + 1, curEnd - (sep1 + 1), StandardCharsets.UTF_8).trim();
        int totalMs = parseLeadingInt(totalStr);
        int curMs = parseLeadingInt(curStr);
        int durationSec = Math.max(0, totalMs / 1000);
        int elapsedSec = Math.max(0, curMs / 1000);
        if (durationSec > 0 && elapsedSec > durationSec) {
            elapsedSec = durationSec;
        }
        trackDurationSec = durationSec;
        trackElapsedSec = elapsedSec;
        trackAnchorElapsedMs = isPlaying ? SystemClock.elapsedRealtime() : 0L;
        notifyState();
    }

    private synchronized void handleMxFrame(String rest) {
        if (rest.length() < 2) return;
        int idx = rest.charAt(0) - '0';
        if (idx < 0 || idx > 9) return;
        String payload = rest.substring(1);
        String addr = payload.length() >= 12 ? normalizeMac(payload.substring(0, 12)) : "";
        String name = payload.length() > 12 ? payload.substring(12).trim() : "";
        if (idx == 0) {
            if (name.length() > 0) btDevice = name;
            if (addr.length() == 12) activeAddr = addr;
            hfpLinked = true;
            a2dpLinked = true;
            avrcpLinked = true;
            cancelReconnect();
            setBtState(BT_CONNECTED);
            notifyState();
            return;
        }
        int slot = idx - 1;
        if (slot >= 0 && slot < MAX_PAIRED && name.length() > 0) {
            while (pairedNames.size() <= slot) {
                pairedNames.add("");
                pairedAddrs.add("");
            }
            pairedNames.set(slot, name);
            pairedAddrs.set(slot, addr);
            if (addr.length() == 12 && addr.equalsIgnoreCase(activeAddr)) {
                activePairedIdx = slot;
                btDevice = name;
            }
            notifyState();
            if (!isConnected()) scheduleReconnect(1500L);
        }
    }

    private static int parseLeadingInt(String s) {
        if (s.length() == 0) return 0;
        char c = s.charAt(0);
        if (c < '0' || c > '9') return 0;
        int value = 0;
        for (int i = 0; i < s.length(); i++) {
            char d = s.charAt(i);
            if (d < '0' || d > '9') break;
            value = value * 10 + (d - '0');
        }
        return value;
    }

    private void applyLinkState(int mapped) {
        if (mapped == BT_DISCONNECTED) {
            if (!hfpLinked && !a2dpLinked && !avrcpLinked) {
                setDisconnectedState();
                notifyState();
                scheduleReconnect(RECONNECT_BASE_MS);
            }
            return;
        }
        if (mapped == BT_CONNECTING && btState == BT_DISCONNECTED) {
            setBtState(BT_CONNECTING);
            notifyState();
            return;
        }
        if (mapped == BT_CONNECTED) {
            onLinkEstablished();
        }
    }

    // ---------------------------------------------------------------- reconnect

    private synchronized void scheduleReconnect(long delayMs) {
        if (released || !autoReconnect) return;
        if (manualDisconnect || isConnected() || pairedNames.isEmpty()) return;
        if (reconnectPending) return;
        reconnectPending = true;
        mainHandler.postDelayed(reconnectRunnable, delayMs);
    }

    private synchronized void scheduleReconnectNext() {
        if (released || !autoReconnect || isConnected() || pairedNames.isEmpty() || manualDisconnect) return;
        if (reconnectPending) return;
        int shift = Math.min(reconnectAttempts - 1, 5);
        if (shift < 0) shift = 0;
        long delay = RECONNECT_BASE_MS << shift;
        if (delay > RECONNECT_MAX_MS) delay = RECONNECT_MAX_MS;
        reconnectPending = true;
        mainHandler.postDelayed(reconnectRunnable, delay);
    }

    private void cancelReconnect() {
        reconnectPending = false;
        reconnectAttempts = 0;
        mainHandler.removeCallbacks(reconnectRunnable);
    }

    // ---------------------------------------------------------------- mock path

    private synchronized void initMockState() {
        pairedNames.clear();
        pairedAddrs.clear();
        discoveredNames.clear();
        discoveredAddrs.clear();
        pairedNames.add("iPhone");
        pairedAddrs.add("001122334455");
        pairedNames.add("Passenger Phone");
        pairedAddrs.add("AABBCCDDEEFF");
        activePairedIdx = 0;
        activeAddr = pairedAddrs.get(0);
        if (preferredMac.length() != 12) {
            preferredMac = activeAddr;
        }
        btEnabled = true;
        scanning = false;
        callAudioOnPhone = false;
        btState = BT_CONNECTED;
        btDevice = pairedNames.get(0);
        hfpLinked = true;
        a2dpLinked = true;
        avrcpLinked = true;
        setPlayingState(true);
        mockTrackIdx = 0;
        applyMockTrack();
        statusToast = "";
        notifyState();
    }

    private void applyMockTrack() {
        trackTitle = MOCK_TRACK_TITLES[mockTrackIdx % MOCK_TRACK_TITLES.length];
        trackArtist = MOCK_TRACK_ARTISTS[mockTrackIdx % MOCK_TRACK_ARTISTS.length];
        resetTrackProgress(MOCK_TRACK_DURATIONS[mockTrackIdx % MOCK_TRACK_DURATIONS.length]);
    }

    private synchronized int clampIndex(int index) {
        if (pairedNames.isEmpty()) return 0;
        if (index < 0) return 0;
        if (index >= pairedNames.size()) return pairedNames.size() - 1;
        return index;
    }

    private synchronized void mockConnect(final int index, boolean showReconnectToast) {
        final int idx = clampIndex(index);
        if (pairedNames.isEmpty()) {
            statusToast = "No paired device";
            notifyState();
            return;
        }
        mockPairToken++;
        if (btState == BT_PAIRING) pairingReturnState = BT_CONNECTED;
        activePairedIdx = idx;
        activeAddr = pairedAddrs.get(idx);
        final String name = pairedNames.get(idx);
        final int token = ++mockConnectToken;
        btState = BT_CONNECTING;
        btDevice = name;
        setPlayingState(false);
        statusToast = showReconnectToast ? "Reconnecting to " + name : "Connecting to " + name;
        notifyState();
        mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                synchronized (BluetoothBridge.this) {
                    if (released || !mockMode || token != mockConnectToken) return;
                    hfpLinked = true;
                    a2dpLinked = true;
                    avrcpLinked = true;
                    btState = BT_CONNECTED;
                    btDevice = name;
                    setPlayingState(true);
                    statusToast = "Connected to " + name;
                    mockTrackIdx = 0;
                    applyMockTrack();
                    notifyState();
                }
            }
        }, 900L);
    }

    private void setBtState(int state) {
        btState = state;
    }

    private synchronized void setToast(String message) {
        statusToast = message;
    }

    private void setDisconnectedState() {
        btState = BT_DISCONNECTED;
        setPlayingState(false);
        resetTrackProgress(0);
        clearCallState();
        btDevice = "Not connected";
        hfpLinked = false;
        a2dpLinked = false;
        avrcpLinked = false;
    }

    private void setPlayingState(boolean playing) {
        if (isPlaying && !playing) {
            trackElapsedSec = getTrackElapsedSec();
            trackAnchorElapsedMs = 0L;
        } else if (!isPlaying && playing) {
            trackAnchorElapsedMs = SystemClock.elapsedRealtime();
        }
        isPlaying = playing;
    }

    private void resetTrackProgress(int durationSec) {
        trackElapsedSec = 0;
        trackDurationSec = Math.max(0, durationSec);
        trackAnchorElapsedMs = isPlaying ? SystemClock.elapsedRealtime() : 0L;
    }

    private void enterIncomingCall(String caller) {
        String clean = caller == null ? "" : caller.trim();
        if (callState == CALL_NONE) {
            callStartElapsedMs = 0L;
            callAudioOnPhone = false;
            if (callMuted) {
                callMuted = false;
                applyMicMute(false);
            }
        }
        callState = CALL_INCOMING;
        if (clean.length() > 0) {
            callCaller = clean;
        } else if (callCaller == null || callCaller.length() == 0) {
            callCaller = "Caller";
        }
    }

    private void enterActiveCall(String caller) {
        String clean = caller == null ? "" : caller.trim();
        if (callState == CALL_NONE) {
            callAudioOnPhone = false;
        }
        if (callState != CALL_ACTIVE) {
            callStartElapsedMs = SystemClock.elapsedRealtime();
        }
        callState = CALL_ACTIVE;
        if (clean.length() > 0) {
            callCaller = clean;
        } else if (callCaller == null || callCaller.length() == 0) {
            callCaller = "Caller";
        }
    }

    private void clearCallState() {
        callState = CALL_NONE;
        callCaller = "";
        callStartElapsedMs = 0L;
        callAudioOnPhone = false;
        if (callMuted) {
            callMuted = false;
            applyMicMute(false);
        }
    }

    private void applyMicMute(boolean muted) {
        if (mockMode || audioManager == null) return;
        try {
            audioManager.setMicrophoneMute(muted);
        } catch (Exception e) {
            Log.w(TAG, "setMicrophoneMute failed: " + e.getMessage());
        }
    }

    private void notifyState() {
        Listener l = listener;
        if (l != null) {
            l.onBluetoothStateChanged();
        }
    }

    private static void closeQuietly(InputStream in) {
        if (in == null) return;
        try {
            in.close();
        } catch (Exception ignored) {
        }
    }

    private static void closeQuietly(OutputStream out) {
        if (out == null) return;
        try {
            out.close();
        } catch (Exception ignored) {
        }
    }

    public synchronized void release() {
        if (released) return;
        released = true;
        cancelReconnect();
        mainHandler.removeCallbacksAndMessages(null);
        try {
            context.unregisterReceiver(btReceiver);
        } catch (Exception ignored) {
        }
        if (bluetoothAdapter != null && androidDiscoveryActive) {
            try {
                bluetoothAdapter.cancelDiscovery();
            } catch (Throwable ignored) {
            }
        }
        if (btFeatureBound) {
            try {
                context.unbindService(btFeatureConnection);
            } catch (Exception ignored) {
            }
            btFeatureBound = false;
            btFeature = null;
            btFeatureAvailable = false;
        }
        serialAvailable = false;
        closeQuietly(serialIn);
        closeQuietly(serialOut);
        if (serialReaderThread != null) serialReaderThread.interrupt();
        if (serialWriterThread != null) serialWriterThread.interrupt();
    }
}
