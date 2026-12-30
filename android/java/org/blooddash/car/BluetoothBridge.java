package org.blooddash.car;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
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

    public static final int MAX_PAIRED = 4;

    public interface Listener {
        void onBluetoothStateChanged();
    }

    private static final String TAG = "BloodDash";
    private static final String GOC_SERIAL = "/dev/goc_serial";
    private static final String BC03_PACKAGE = "com.bt.bc03";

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
    private static final String ACTION_MCU_STATE_CHANGE = "com.nwd.action.ACTION_MCU_STATE_CHANGE";

    private static final long RECONNECT_BASE_MS = 2000L;
    private static final long RECONNECT_MAX_MS = 30000L;

    private static final String[] MOCK_TRACK_TITLES = {
            "Neon Drive", "Night Circuit", "Open Road", "City Lights", "Horizon"
    };
    private static final String[] MOCK_TRACK_ARTISTS = {
            "Synthwave Radio", "Analog Waves", "Midnight FM", "Coastal Beats", "Afterglow"
    };

    private final Context context;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Listener listener;

    private boolean started = false;
    private boolean released = false;
    private boolean mockMode = false;
    private boolean serialEnabled = false;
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

    private boolean hfpLinked = false;
    private boolean a2dpLinked = false;
    private boolean avrcpLinked = false;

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
            reconnectPending = false;
            if (released) return;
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
                if (activeAddr.length() == 12) {
                    sendAt("AT#MI" + activeAddr);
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
    };

    private final BroadcastReceiver btReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            handleBroadcast(intent);
        }
    };

    public BluetoothBridge(Context context) {
        this.context = context.getApplicationContext();
    }

    public void setListener(Listener listener) {
        this.listener = listener;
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
        filter.addAction(ACTION_MCU_STATE_CHANGE);
        context.registerReceiver(btReceiver, filter);

        boolean hasSerial = new File(GOC_SERIAL).exists();
        boolean hasBc03 = isPackageInstalled(BC03_PACKAGE);
        if (!hasSerial && !hasBc03) {
            mockMode = true;
            initMockState();
            return;
        }

        mockMode = false;
        serialEnabled = hasSerial;
        if (serialEnabled) {
            startSerialThreads();
            sendAt("AT#MG");
            sendAt("AT#CY");
            sendAt("AT#MV");
            sendAt("AT#MX");
            sendAt("AT#MX0");
        } else {
            broadcastQueryId3();
        }
    }

    private boolean isPackageInstalled(String pkg) {
        try {
            context.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    public boolean isMockMode() {
        return mockMode;
    }

    public boolean isConnected() {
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

    // ---------------------------------------------------------------- commands

    public void enterPairMode() {
        manualDisconnect = false;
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
            }, 2200L);
            mainHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (released || !mockMode || token != mockPairToken || btState != BT_PAIRING) return;
                    if (pairingReturnState == BT_CONNECTED && !pairedNames.isEmpty()) {
                        activePairedIdx = clampIndex(activePairedIdx);
                        activeAddr = pairedAddrs.get(activePairedIdx);
                        btDevice = pairedNames.get(activePairedIdx);
                        btState = BT_CONNECTED;
                        isPlaying = true;
                    } else {
                        btState = BT_DISCONNECTED;
                    }
                    statusToast = "Pairing mode ended";
                    notifyState();
                }
            }, 5000L);
            return;
        }

        btState = BT_PAIRING;
        setToast("Pairing mode active");
        if (serialAvailable) {
            sendAt("AT#DS1");
            sendAt("AT#SD");
        }
        notifyState();
        mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (released || mockMode) return;
                if (serialAvailable) sendAt("AT#DS0");
                finishPairingState();
            }
        }, 60000L);
    }

    private void finishPairingState() {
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

    public void reconnect() {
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
            if (activeAddr.length() == 12) {
                sendAt("AT#MI" + activeAddr);
            } else {
                sendAt("AT#MI");
            }
            sendAt("AT#DC");
        } else {
            reconnectViaBroadcast();
        }
        notifyState();
    }

    public void disconnect() {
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

    public void connectDevice(int index) {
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

    public void forgetDevice(int index) {
        if (index < 0 || index >= pairedNames.size()) {
            setToast("No device to forget");
            notifyState();
            return;
        }
        String name = pairedNames.get(index);
        if (!mockMode && serialAvailable) {
            sendAt("AT#CV" + (index + 1));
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

    public void nextTrack() {
        if (mockMode) {
            mockTrackIdx = (mockTrackIdx + 1) % MOCK_TRACK_TITLES.length;
            applyMockTrack();
            isPlaying = true;
            notifyState();
            return;
        }
        isPlaying = true;
        if (serialAvailable) {
            sendAt("AT#MD");
        } else {
            sendNwdMediaCommand(2);
        }
        notifyState();
    }

    public void previousTrack() {
        if (mockMode) {
            mockTrackIdx = (mockTrackIdx - 1 + MOCK_TRACK_TITLES.length) % MOCK_TRACK_TITLES.length;
            applyMockTrack();
            isPlaying = true;
            notifyState();
            return;
        }
        isPlaying = true;
        if (serialAvailable) {
            sendAt("AT#ME");
        } else {
            sendNwdMediaCommand(3);
        }
        notifyState();
    }

    public void playPause() {
        if (mockMode) {
            isPlaying = !isPlaying;
            statusToast = isPlaying ? "Playing" : "Paused";
            notifyState();
            return;
        }
        boolean targetPlay = !isPlaying;
        isPlaying = targetPlay;
        if (serialAvailable) {
            sendAt(targetPlay ? "AT#MA" : "AT#MJ");
        } else {
            sendNwdMediaCommand(targetPlay ? 0 : 1);
        }
        notifyState();
    }

    public void play() {
        if (mockMode) {
            isPlaying = true;
            notifyState();
            return;
        }
        isPlaying = true;
        if (serialAvailable) {
            sendAt("AT#MA");
        } else {
            sendNwdMediaCommand(0);
        }
        notifyState();
    }

    public void pause() {
        if (mockMode) {
            isPlaying = false;
            notifyState();
            return;
        }
        isPlaying = false;
        if (serialAvailable) {
            sendAt("AT#MJ");
        } else {
            sendNwdMediaCommand(1);
        }
        notifyState();
    }

    public void voiceDial() {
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

    public void answerCall() {
        if (mockMode) {
            statusToast = "Call answered";
            notifyState();
            return;
        }
        if (serialAvailable) {
            sendAt("AT#CE");
        }
    }

    public void hangUpCall() {
        if (mockMode) {
            statusToast = "Call ended";
            notifyState();
            return;
        }
        if (serialAvailable) {
            sendAt("AT#CG");
        }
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
            serialAvailable = true;
            startSerialReader(in);
        } catch (Exception e) {
            Log.w(TAG, "GOC serial unavailable, using broadcasts: " + e.getMessage());
            serialAvailable = false;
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
                serialAvailable = false;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        scheduleReconnect(RECONNECT_BASE_MS);
                    }
                });
            }
        } finally {
            serialAvailable = false;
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
            if (!released) {
                serialAvailable = false;
            }
        }
    }

    private void sendAt(String command) {
        if (!serialEnabled || released) return;
        if (writeQueue.size() >= 60) writeQueue.poll();
        writeQueue.offer(command);
    }

    private void reconnectViaBroadcast() {
        Intent intent = new Intent(ACTION_BT_START_SERVICE);
        intent.setPackage(BC03_PACKAGE);
        context.sendBroadcast(intent);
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

    private void handleBroadcast(Intent intent) {
        if (released) return;
        String action = intent.getAction();
        if (Intent.ACTION_SCREEN_ON.equals(action)) {
            manualDisconnect = false;
            if (!isConnected() && !pairedNames.isEmpty()) {
                scheduleReconnect(400L);
            }
            return;
        }
        if (ACTION_BT_STATE_CHANGE.equals(action)) {
            int state = intent.getIntExtra("extra_bt_state", -1);
            if (state == 3) {
                hfpLinked = true;
                if (btState < BT_CONNECTED) {
                    setBtState(BT_CONNECTED);
                    notifyState();
                }
            } else if (state == 0) {
                hfpLinked = false;
                a2dpLinked = false;
                avrcpLinked = false;
                setDisconnectedState();
                notifyState();
            } else if (state == 1 || state == 2) {
                if (btState == BT_DISCONNECTED) {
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
            isPlaying = false;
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
            if (title != null) trackTitle = title;
            if (artist != null) trackArtist = artist;
            notifyState();
            return;
        }
        if (ACTION_BT_MUSIC_PLAY.equals(action)) {
            isPlaying = true;
            notifyState();
            return;
        }
        if (ACTION_BT_MUSIC_PAUSE.equals(action)) {
            isPlaying = false;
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
                if (!isConnected() && !pairedNames.isEmpty()) {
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

    private void rememberPaired(String name, String address) {
        if (address.length() != 12 || name.length() == 0) return;
        for (int i = 0; i < pairedAddrs.size(); i++) {
            if (pairedAddrs.get(i).equalsIgnoreCase(address)) {
                pairedNames.set(i, name);
                if (pairedNames.get(i).equals(btDevice) || activeAddr.equalsIgnoreCase(address)) {
                    activePairedIdx = i;
                    activeAddr = address;
                }
                return;
            }
        }
        if (pairedNames.size() >= MAX_PAIRED) return;
        pairedNames.add(name);
        pairedAddrs.add(address);
        if (activeAddr.length() == 12 && activeAddr.equalsIgnoreCase(address)) {
            activePairedIdx = pairedNames.size() - 1;
        }
    }

    private void handleSerialFrame(byte[] raw) {
        if (raw.length < 2) return;
        String op = new String(raw, 0, 2, StandardCharsets.UTF_8);
        if ("MI".equals(op)) {
            handleMetadata(raw);
            return;
        }
        String rest = new String(raw, 2, raw.length - 2, StandardCharsets.UTF_8).trim();
        if ("MG".equals(op)) {
            int n = parseLeadingInt(rest);
            hfpLinked = n >= 3;
            int mapped = n == 1 ? BT_DISCONNECTED : (n == 2 ? BT_CONNECTING : BT_CONNECTED);
            applyLinkState(mapped);
            return;
        }
        if ("MU".equals(op)) {
            int n = parseLeadingInt(rest);
            a2dpLinked = n >= 3;
            int mapped = n == 1 ? BT_DISCONNECTED : (n == 2 ? BT_CONNECTING : BT_CONNECTED);
            applyLinkState(mapped);
            if (n == 4) {
                isPlaying = true;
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
            isPlaying = true;
            onLinkEstablished();
            return;
        }
        if ("MY".equals(op)) {
            a2dpLinked = false;
            isPlaying = false;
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
                statusToast = "Found " + rest.substring(12);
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
        trackTitle = title;
        trackArtist = artist;
        notifyState();
    }

    private void handleMxFrame(String rest) {
        if (rest.length() < 2) return;
        int idx = rest.charAt(0) - '0';
        if (idx < 0 || idx > 9) return;
        String payload = rest.substring(1);
        String addr = payload.length() >= 12 ? payload.substring(0, 12) : "";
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

    private void scheduleReconnect(long delayMs) {
        if (released || mockMode && manualDisconnect) return;
        if (manualDisconnect || isConnected() || pairedNames.isEmpty()) return;
        if (reconnectPending) return;
        reconnectPending = true;
        mainHandler.postDelayed(reconnectRunnable, delayMs);
    }

    private void scheduleReconnectNext() {
        if (released || isConnected() || pairedNames.isEmpty() || manualDisconnect) return;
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

    private void initMockState() {
        pairedNames.clear();
        pairedAddrs.clear();
        pairedNames.add("iPhone");
        pairedAddrs.add("001122334455");
        pairedNames.add("Passenger Phone");
        pairedAddrs.add("AABBCCDDEEFF");
        activePairedIdx = 0;
        activeAddr = pairedAddrs.get(0);
        btState = BT_CONNECTED;
        btDevice = pairedNames.get(0);
        hfpLinked = true;
        a2dpLinked = true;
        avrcpLinked = true;
        isPlaying = true;
        mockTrackIdx = 0;
        applyMockTrack();
        statusToast = "";
        notifyState();
    }

    private void applyMockTrack() {
        trackTitle = MOCK_TRACK_TITLES[mockTrackIdx % MOCK_TRACK_TITLES.length];
        trackArtist = MOCK_TRACK_ARTISTS[mockTrackIdx % MOCK_TRACK_ARTISTS.length];
    }

    private int clampIndex(int index) {
        if (pairedNames.isEmpty()) return 0;
        if (index < 0) return 0;
        if (index >= pairedNames.size()) return pairedNames.size() - 1;
        return index;
    }

    private void mockConnect(final int index, boolean showReconnectToast) {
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
        isPlaying = false;
        statusToast = showReconnectToast ? "Reconnecting to " + name : "Connecting to " + name;
        notifyState();
        mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (released || !mockMode || token != mockConnectToken) return;
                hfpLinked = true;
                a2dpLinked = true;
                avrcpLinked = true;
                btState = BT_CONNECTED;
                btDevice = name;
                isPlaying = true;
                statusToast = "Connected to " + name;
                mockTrackIdx = 0;
                applyMockTrack();
                notifyState();
            }
        }, 900L);
    }

    private void setBtState(int state) {
        btState = state;
    }

    private void setToast(String message) {
        statusToast = message;
    }

    private void setDisconnectedState() {
        btState = BT_DISCONNECTED;
        isPlaying = false;
        btDevice = "Not connected";
        hfpLinked = false;
        a2dpLinked = false;
        avrcpLinked = false;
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

    public void release() {
        if (released) return;
        released = true;
        cancelReconnect();
        mainHandler.removeCallbacksAndMessages(null);
        try {
            context.unregisterReceiver(btReceiver);
        } catch (Exception ignored) {
        }
        serialAvailable = false;
        closeQuietly(serialIn);
        closeQuietly(serialOut);
        if (serialReaderThread != null) serialReaderThread.interrupt();
        if (serialWriterThread != null) serialWriterThread.interrupt();
    }
}
