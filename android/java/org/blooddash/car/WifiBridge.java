package org.blooddash.car;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.DhcpInfo;
import android.net.NetworkInfo;
import android.net.wifi.ScanResult;
import android.net.wifi.SupplicantState;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.util.Log;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * Thin API 25 WifiManager adapter for Blood's in-app Wi-Fi manager.
 * All UI, password validation, hidden-SSID flows, and saved-network panels live in Blood;
 * this bridge only reads WifiManager state, streams scan/saved/details metadata back through
 * JNI, and applies connect/forget/disconnect commands. Payloads may contain credentials and
 * must never be logged or echoed to toasts.
 */
public class WifiBridge {
    public static final int MAX_NETWORKS = 4;
    public static final int MAX_SAVED = 24;

    public static final int CMD_WIFI_CONNECT_WPA = 5101;
    public static final int CMD_WIFI_CONNECT_HIDDEN = 5102;
    public static final int CMD_WIFI_FORGET_SAVED = 5103;
    public static final int CMD_WIFI_CONNECT_SAVED = 5104;
    public static final int CMD_WIFI_DISCONNECT = 5105;

    public interface Listener {
        void onWifiStateChanged();

        void onWifiMessage(String message);
    }

    private static final String TAG = "BloodDash";
    private static final String UNKNOWN_SSID = "<unknown ssid>";
    private static final int NO_DBM = -100;

    private static final class NetworkEntry {
        String ssid;
        int rssi;
        int signal;
        int netId;
        boolean connected;
        boolean saved;
        boolean secured;
    }

    private final Context context;
    private final WifiManager wifiManager;
    private final ConnectivityManager connectivityManager;
    private Listener listener;
    private boolean registered = false;

    private boolean enabled = false;
    private boolean connected = false;
    private int signalLevel = 0;
    private String currentSsid = "";
    private int scanCount = 0;
    private final String[] scanSsids = new String[]{"", "", "", ""};
    private int savedMask = 0;
    private int securedMask = 0;
    private int connectedIdx = -1;
    private final int[] scanDbms = new int[]{NO_DBM, NO_DBM, NO_DBM, NO_DBM};
    private final int[] scanSignals = new int[]{0, 0, 0, 0};
    private String details = "";
    private String savedNetworks = "";
    private final NetworkEntry[] entries = new NetworkEntry[MAX_NETWORKS];

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            if (intent != null && WifiManager.SUPPLICANT_STATE_CHANGED_ACTION.equals(intent.getAction())) {
                int error = intent.getIntExtra(WifiManager.EXTRA_SUPPLICANT_ERROR, -1);
                if (error == WifiManager.ERROR_AUTHENTICATING) {
                    notifyMessage("Wrong Wi-Fi password");
                }
            }
            refreshState(true);
        }
    };

    public WifiBridge(Context context) {
        this.context = context.getApplicationContext();
        this.wifiManager = (WifiManager) this.context.getSystemService(Context.WIFI_SERVICE);
        this.connectivityManager = (ConnectivityManager) this.context.getSystemService(Context.CONNECTIVITY_SERVICE);
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void start() {
        if (!registered) {
            IntentFilter filter = new IntentFilter();
            filter.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
            filter.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
            filter.addAction(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION);
            filter.addAction(WifiManager.SUPPLICANT_STATE_CHANGED_ACTION);
            try {
                context.registerReceiver(receiver, filter);
                registered = true;
            } catch (Exception e) {
                Log.w(TAG, "Failed to register Wi-Fi receiver: " + e.getMessage());
            }
        }
        refreshState(false);
    }

    public void stop() {
        if (registered) {
            try {
                context.unregisterReceiver(receiver);
            } catch (IllegalArgumentException ignored) {
            }
            registered = false;
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isConnected() {
        return connected;
    }

    public int getSignalLevel() {
        return signalLevel;
    }

    public String getSsid() {
        return currentSsid;
    }

    public int getScanCount() {
        return scanCount;
    }

    public String[] getScanSsids() {
        return Arrays.copyOf(scanSsids, MAX_NETWORKS);
    }

    public int getSavedMask() {
        return savedMask;
    }

    public int getSecuredMask() {
        return securedMask;
    }

    public int getConnectedIdx() {
        return connectedIdx;
    }

    public int getScanDbm(int idx) {
        if (idx < 0 || idx >= MAX_NETWORKS) return NO_DBM;
        return scanDbms[idx];
    }

    public int getScanSignal(int idx) {
        if (idx < 0 || idx >= MAX_NETWORKS) return 0;
        return scanSignals[idx];
    }

    public String getDetails() {
        return details;
    }

    public String getSavedNetworks() {
        return savedNetworks;
    }

    private void notifyMessage(String message) {
        if (listener != null) listener.onWifiMessage(message);
    }

    public void setWifiEnabled(boolean enable) {
        if (wifiManager == null) return;
        try {
            wifiManager.setWifiEnabled(enable);
        } catch (Exception e) {
            Log.w(TAG, "setWifiEnabled(" + enable + ") failed: " + e.getMessage());
        }
        refreshState(true);
    }

    public void triggerScan() {
        if (wifiManager == null) return;
        try {
            if (wifiManager.isWifiEnabled()) {
                wifiManager.startScan();
            }
        } catch (Exception e) {
            Log.w(TAG, "startScan() failed: " + e.getMessage());
        }
        refreshState(true);
    }

    public void disconnectCurrent() {
        if (wifiManager == null) return;
        try {
            wifiManager.disconnect();
        } catch (Exception e) {
            Log.w(TAG, "disconnect() failed: " + e.getMessage());
        }
        refreshState(true);
    }

    @SuppressWarnings("deprecation")
    public void connectSaved(String ssid) {
        if (wifiManager == null) return;
        String target = cleanPlainSsid(ssid);
        if (target.length() == 0) return;
        try {
            int netId = findConfiguredNetId(target);
            if (netId != -1) {
                wifiManager.disconnect();
                wifiManager.enableNetwork(netId, true);
                wifiManager.reconnect();
                wifiManager.saveConfiguration();
            } else {
                notifyMessage("Saved network not found");
            }
        } catch (Exception e) {
            Log.w(TAG, "connectSaved failed");
        }
        refreshState(true);
    }

    @SuppressWarnings("deprecation")
    public void forgetNetwork(String ssid) {
        if (wifiManager == null) return;
        String target = cleanPlainSsid(ssid);
        if (target.length() == 0) return;
        try {
            int netId = findConfiguredNetId(target);
            if (netId != -1) {
                if (connected && currentSsid.equals(target)) {
                    wifiManager.disconnect();
                }
                wifiManager.removeNetwork(netId);
                wifiManager.saveConfiguration();
            }
        } catch (Exception e) {
            Log.w(TAG, "forgetNetwork failed");
        }
        refreshState(true);
    }

    public void connectNetwork(int idx) {
        if (wifiManager == null || idx < 0 || idx >= scanCount) return;
        NetworkEntry entry = entries[idx];
        if (entry == null || entry.ssid == null || entry.ssid.length() == 0) return;

        try {
            if (entry.saved && entry.netId != -1) {
                wifiManager.disconnect();
                wifiManager.enableNetwork(entry.netId, true);
                wifiManager.reconnect();
                wifiManager.saveConfiguration();
            } else if (!entry.secured) {
                WifiConfiguration cfg = new WifiConfiguration();
                cfg.SSID = quoteSsid(entry.ssid);
                cfg.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE);
                if (applyAndEnable(cfg) == -1) {
                    notifyMessage("Unable to connect");
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "connectNetwork failed");
        }
        refreshState(true);
    }

    public void connectWpa(String ssid, String password) {
        connectProtected(ssid, password, false);
    }

    public void connectHidden(String ssid, String password) {
        connectProtected(ssid, password, true);
    }

    private void connectProtected(String ssid, String password, boolean hidden) {
        if (wifiManager == null) return;
        if (ssid == null || containsLineBreak(ssid)) {
            notifyMessage("Invalid network name");
            return;
        }
        String target = cleanPlainSsid(ssid);
        if (target.length() == 0) return;
        String pass = password == null ? "" : password;
        if (containsLineBreak(pass)) {
            notifyMessage("Invalid password");
            return;
        }
        if (pass.length() > 0) {
            boolean hex64 = pass.length() == 64 && isHex64(pass);
            if (!hex64 && (pass.length() < 8 || pass.length() > 63)) {
                notifyMessage("Password must be 8-63 characters");
                return;
            }
        }
        try {
            WifiConfiguration cfg = buildConfiguration(target, pass, hidden);
            if (applyAndEnable(cfg) == -1) {
                notifyMessage("Unable to connect to " + target);
            }
        } catch (Exception e) {
            // Never include payload/password data in logs.
            Log.w(TAG, "connectProtected failed");
            notifyMessage("Unable to connect to " + target);
        }
        refreshState(true);
    }

    private WifiConfiguration buildConfiguration(String ssid, String password, boolean hidden) {
        WifiConfiguration cfg = new WifiConfiguration();
        cfg.SSID = quoteSsid(ssid);
        cfg.hiddenSSID = hidden;
        if (password == null || password.length() == 0) {
            cfg.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE);
            return cfg;
        }
        cfg.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK);
        cfg.allowedAuthAlgorithms.clear();
        cfg.allowedAuthAlgorithms.set(WifiConfiguration.AuthAlgorithm.OPEN);
        cfg.allowedProtocols.set(WifiConfiguration.Protocol.WPA);
        cfg.allowedProtocols.set(WifiConfiguration.Protocol.RSN);
        cfg.allowedPairwiseCiphers.set(WifiConfiguration.PairwiseCipher.TKIP);
        cfg.allowedPairwiseCiphers.set(WifiConfiguration.PairwiseCipher.CCMP);
        cfg.allowedGroupCiphers.set(WifiConfiguration.GroupCipher.WEP40);
        cfg.allowedGroupCiphers.set(WifiConfiguration.GroupCipher.WEP104);
        cfg.allowedGroupCiphers.set(WifiConfiguration.GroupCipher.TKIP);
        cfg.allowedGroupCiphers.set(WifiConfiguration.GroupCipher.CCMP);
        if (password.length() == 64 && isHex64(password)) {
            cfg.preSharedKey = password;
        } else {
            cfg.preSharedKey = quotePassphrase(password, ssid);
        }
        return cfg;
    }

    @SuppressWarnings("deprecation")
    private int applyAndEnable(WifiConfiguration cfg) {
        if (wifiManager == null) return -1;
        WifiConfiguration existing = findConfiguredConfig(cleanSsid(cfg.SSID));
        int netId;
        if (existing != null) {
            cfg.networkId = existing.networkId;
            netId = wifiManager.updateNetwork(cfg);
        } else {
            netId = wifiManager.addNetwork(cfg);
        }
        if (netId == -1) return -1;
        wifiManager.saveConfiguration();
        wifiManager.disconnect();
        wifiManager.enableNetwork(netId, true);
        wifiManager.reconnect();
        wifiManager.saveConfiguration();
        return netId;
    }

    @SuppressWarnings("deprecation")
    private WifiConfiguration findConfiguredConfig(String ssid) {
        if (wifiManager == null || ssid.length() == 0) return null;
        try {
            List<WifiConfiguration> configured = wifiManager.getConfiguredNetworks();
            if (configured == null) return null;
            for (WifiConfiguration cfg : configured) {
                if (cfg == null) continue;
                if (cleanSsid(cfg.SSID).equals(ssid)) return cfg;
            }
        } catch (Exception e) {
            Log.w(TAG, "getConfiguredNetworks() failed: " + e.getMessage());
        }
        return null;
    }

    @SuppressWarnings("deprecation")
    private int findConfiguredNetId(String ssid) {
        WifiConfiguration cfg = findConfiguredConfig(ssid);
        return cfg == null ? -1 : cfg.networkId;
    }

    @SuppressWarnings("deprecation")
    private void refreshState(boolean onlyIfChanged) {
        boolean nextEnabled = false;
        boolean nextConnected = false;
        int nextSignal = 0;
        String nextSsid = "";
        int nextCount = 0;
        int nextSavedMask = 0;
        int nextSecuredMask = 0;
        int nextConnIdx = -1;
        String[] nextSsids = new String[]{"", "", "", ""};
        int[] nextDbms = new int[]{NO_DBM, NO_DBM, NO_DBM, NO_DBM};
        int[] nextSignals = new int[]{0, 0, 0, 0};
        NetworkEntry[] nextEntries = new NetworkEntry[MAX_NETWORKS];
        String nextDetails = "";
        String nextSaved = "";

        if (wifiManager != null) {
            try {
                nextEnabled = wifiManager.isWifiEnabled();
            } catch (Exception e) {
                Log.w(TAG, "isWifiEnabled() failed: " + e.getMessage());
            }

            int infoRssi = -100;
            if (nextEnabled) {
                try {
                    WifiInfo info = wifiManager.getConnectionInfo();
                    if (info != null) {
                        String cleaned = cleanSsid(info.getSSID());
                        boolean linkUp = isWifiTransportConnected()
                                || (info.getNetworkId() != -1 && info.getSupplicantState() == SupplicantState.COMPLETED);
                        if (linkUp && cleaned.length() > 0) {
                            nextConnected = true;
                            nextSsid = cleaned;
                            infoRssi = info.getRssi();
                            nextSignal = clamp(WifiManager.calculateSignalLevel(infoRssi, 5), 0, 4);
                            nextDetails = buildConnectionDetails(info);
                        }
                    }
                } catch (Exception e) {
                    Log.w(TAG, "getConnectionInfo() failed: " + e.getMessage());
                }

                Map<String, Integer> savedIds = new LinkedHashMap<String, Integer>();
                Map<String, Boolean> savedSecured = new HashMap<String, Boolean>();
                List<String> savedSsids = new ArrayList<String>();
                try {
                    List<WifiConfiguration> configured = wifiManager.getConfiguredNetworks();
                    if (configured != null) {
                        for (WifiConfiguration cfg : configured) {
                            if (cfg == null) continue;
                            String ssid = cleanSsid(cfg.SSID);
                            if (ssid.length() == 0) continue;
                            if (!savedIds.containsKey(ssid)) {
                                savedIds.put(ssid, cfg.networkId);
                                savedSecured.put(ssid, isConfigSecured(cfg));
                                if (savedSsids.size() < MAX_SAVED) {
                                    savedSsids.add(ssid);
                                }
                            }
                        }
                    }
                } catch (Exception e) {
                    Log.w(TAG, "getConfiguredNetworks() failed: " + e.getMessage());
                }
                StringBuilder savedBuilder = new StringBuilder();
                for (int i = 0; i < savedSsids.size(); i++) {
                    if (i > 0) savedBuilder.append('\n');
                    savedBuilder.append(sanitizeLine(savedSsids.get(i)));
                }
                nextSaved = savedBuilder.toString();

                Map<String, NetworkEntry> bySsid = new HashMap<String, NetworkEntry>();
                try {
                    List<ScanResult> results = wifiManager.getScanResults();
                    if (results != null) {
                        for (ScanResult sr : results) {
                            if (sr == null) continue;
                            String ssid = cleanPlainSsid(sr.SSID);
                            if (ssid.length() == 0) continue;
                            boolean sec = isSecured(sr.capabilities);
                            Integer netId = savedIds.get(ssid);
                            NetworkEntry existing = bySsid.get(ssid);
                            if (existing == null) {
                                NetworkEntry ne = new NetworkEntry();
                                ne.ssid = ssid;
                                ne.rssi = sr.level;
                                ne.signal = clamp(WifiManager.calculateSignalLevel(sr.level, 5), 0, 4);
                                ne.netId = netId != null ? netId : -1;
                                ne.saved = netId != null;
                                ne.connected = nextConnected && ssid.equals(nextSsid);
                                ne.secured = sec;
                                bySsid.put(ssid, ne);
                            } else if (sr.level > existing.rssi) {
                                existing.rssi = sr.level;
                                existing.signal = clamp(WifiManager.calculateSignalLevel(sr.level, 5), 0, 4);
                                existing.secured = existing.secured || sec;
                            }
                        }
                    }
                } catch (Exception e) {
                    Log.w(TAG, "getScanResults() failed: " + e.getMessage());
                }

                for (Map.Entry<String, Integer> saved : savedIds.entrySet()) {
                    String ssid = saved.getKey();
                    if (!bySsid.containsKey(ssid)) {
                        NetworkEntry ne = new NetworkEntry();
                        ne.ssid = ssid;
                        boolean isConn = nextConnected && ssid.equals(nextSsid);
                        ne.rssi = isConn ? infoRssi : NO_DBM;
                        ne.signal = isConn ? clamp(WifiManager.calculateSignalLevel(infoRssi, 5), 0, 4) : 0;
                        ne.netId = saved.getValue();
                        ne.saved = true;
                        ne.connected = isConn;
                        Boolean cfgSec = savedSecured.get(ssid);
                        ne.secured = cfgSec != null ? cfgSec : true;
                        bySsid.put(ssid, ne);
                    }
                }

                // Emulator fallback: report real connected SSID (e.g. AndroidWifi) even when scan returns empty.
                if (nextConnected && nextSsid.length() > 0 && !bySsid.containsKey(nextSsid)) {
                    NetworkEntry ne = new NetworkEntry();
                    ne.ssid = nextSsid;
                    ne.rssi = infoRssi;
                    ne.signal = clamp(WifiManager.calculateSignalLevel(infoRssi, 5), 0, 4);
                    Integer netId = savedIds.get(nextSsid);
                    ne.netId = netId != null ? netId : -1;
                    ne.saved = netId != null;
                    ne.connected = true;
                    ne.secured = false;
                    bySsid.put(nextSsid, ne);
                }

                List<NetworkEntry> sorted = new ArrayList<NetworkEntry>(bySsid.values());
                Collections.sort(sorted, new Comparator<NetworkEntry>() {
                    @Override
                    public int compare(NetworkEntry a, NetworkEntry b) {
                        if (a.connected != b.connected) return a.connected ? -1 : 1;
                        if (a.saved != b.saved) return a.saved ? -1 : 1;
                        if (a.rssi != b.rssi) return b.rssi - a.rssi;
                        return a.ssid.compareToIgnoreCase(b.ssid);
                    }
                });

                nextCount = Math.min(MAX_NETWORKS, sorted.size());
                for (int i = 0; i < nextCount; i++) {
                    NetworkEntry ne = sorted.get(i);
                    nextEntries[i] = ne;
                    nextSsids[i] = ne.ssid;
                    nextDbms[i] = ne.rssi;
                    nextSignals[i] = ne.signal;
                    if (ne.saved) nextSavedMask |= (1 << i);
                    if (ne.secured) nextSecuredMask |= (1 << i);
                    if (ne.connected) nextConnIdx = i;
                }
            }
        }

        boolean changed = nextEnabled != enabled
                || nextConnected != connected
                || nextSignal != signalLevel
                || !nextSsid.equals(currentSsid)
                || nextCount != scanCount
                || nextSavedMask != savedMask
                || nextSecuredMask != securedMask
                || nextConnIdx != connectedIdx
                || !Arrays.equals(nextSsids, scanSsids)
                || !Arrays.equals(nextDbms, scanDbms)
                || !Arrays.equals(nextSignals, scanSignals)
                || !nextDetails.equals(details)
                || !nextSaved.equals(savedNetworks);

        enabled = nextEnabled;
        connected = nextConnected;
        signalLevel = nextSignal;
        currentSsid = nextSsid;
        scanCount = nextCount;
        savedMask = nextSavedMask;
        securedMask = nextSecuredMask;
        connectedIdx = nextConnIdx;
        details = nextDetails;
        savedNetworks = nextSaved;
        for (int i = 0; i < MAX_NETWORKS; i++) {
            scanSsids[i] = nextSsids[i];
            scanDbms[i] = nextDbms[i];
            scanSignals[i] = nextSignals[i];
            entries[i] = nextEntries[i];
        }

        if ((!onlyIfChanged || changed) && listener != null) {
            listener.onWifiStateChanged();
        }
    }

    @SuppressWarnings("deprecation")
    private String buildConnectionDetails(WifiInfo info) {
        String ip = "";
        String gw = "";
        String dns = "";
        try {
            DhcpInfo dhcp = wifiManager.getDhcpInfo();
            int ipInt = (dhcp != null && dhcp.ipAddress != 0) ? dhcp.ipAddress : info.getIpAddress();
            ip = formatIpv4(ipInt);
            if (dhcp != null) {
                gw = formatIpv4(dhcp.gateway);
                dns = formatIpv4(dhcp.dns1);
                if (dns.length() == 0) dns = formatIpv4(dhcp.dns2);
                if (dns.length() == 0) dns = formatIpv4(dhcp.serverAddress);
            }
        } catch (Exception e) {
            Log.w(TAG, "getDhcpInfo() failed: " + e.getMessage());
        }
        if (ip.length() == 0) ip = formatIpv4(info.getIpAddress());
        StringBuilder b = new StringBuilder();
        b.append(ip.length() > 0 ? ip : "Connected");
        if (gw.length() > 0) b.append(" · GW ").append(gw);
        if (dns.length() > 0) b.append(" · DNS ").append(dns);
        int linkMbps = info.getLinkSpeed();
        if (linkMbps > 0 && linkMbps < 10000) b.append(" · ").append(linkMbps).append(" Mbps");
        int rssi = info.getRssi();
        if (rssi < 0 && rssi > -127) b.append(" · ").append(rssi).append(" dBm");
        return b.toString();
    }

    @SuppressWarnings("deprecation")
    private boolean isWifiTransportConnected() {
        if (connectivityManager == null) return false;
        try {
            NetworkInfo ni = connectivityManager.getNetworkInfo(ConnectivityManager.TYPE_WIFI);
            return ni != null && ni.isConnected();
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean containsLineBreak(String s) {
        return s != null && (s.indexOf('\r') >= 0 || s.indexOf('\n') >= 0);
    }

    /** Cleans a user/scan SSID without decoding unquoted hex-looking text. */
    private static String cleanPlainSsid(String raw) {
        if (raw == null) return "";
        String s = raw.replace("\r", "").replace("\n", "").trim();
        if (s.length() >= 2 && s.charAt(0) == '"' && s.charAt(s.length() - 1) == '"') {
            s = s.substring(1, s.length() - 1);
        }
        if (s.length() == 0 || UNKNOWN_SSID.equalsIgnoreCase(s)) {
            return "";
        }
        return s;
    }

    /** Cleans framework SSID form, decoding Android's unquoted hex SSID representation when needed. */
    private static String cleanSsid(String raw) {
        if (raw == null) return "";
        String s = raw.replace("\r", "").replace("\n", "").trim();
        if (s.length() >= 2 && s.charAt(0) == '"' && s.charAt(s.length() - 1) == '"') {
            s = s.substring(1, s.length() - 1);
        } else if (s.length() >= 4 && (s.length() % 2) == 0 && isHexString(s)) {
            String decoded = decodeHexUtf8(s);
            if (decoded != null) s = decoded;
        }
        if (s.length() == 0 || UNKNOWN_SSID.equalsIgnoreCase(s)) {
            return "";
        }
        return s;
    }

    private static String sanitizeLine(String s) {
        if (s == null) return "";
        return s.replace('\n', ' ').replace('\r', ' ');
    }

    private static boolean isHexString(String s) {
        if (s == null || s.length() == 0) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex) return false;
        }
        return true;
    }

    private static String decodeHexUtf8(String hex) {
        try {
            int n = hex.length() / 2;
            byte[] bytes = new byte[n];
            for (int i = 0; i < n; i++) {
                int hi = Character.digit(hex.charAt(i * 2), 16);
                int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
                if (hi < 0 || lo < 0) return null;
                bytes[i] = (byte) ((hi << 4) | lo);
            }
            CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            String decoded = decoder.decode(ByteBuffer.wrap(bytes)).toString();
            if (decoded.length() == 0) return null;
            for (int i = 0; i < decoded.length(); i++) {
                char c = decoded.charAt(i);
                if (c < 0x20 || c == 0x7F) return null;
            }
            return decoded;
        } catch (CharacterCodingException e) {
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String bytesToHex(byte[] bytes) {
        char[] digits = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = digits[v >>> 4];
            out[i * 2 + 1] = digits[v & 0x0F];
        }
        return new String(out);
    }

    private static String quoteSsid(String ssid) {
        // API 25 wpa_supplicant treats quoted bytes literally, so backslash escaping corrupts
        // quotes/backslashes. Use Android's unquoted hex form for those bytes instead.
        if (ssid.indexOf('"') >= 0 || ssid.indexOf('\\') >= 0) {
            return bytesToHex(ssid.getBytes(StandardCharsets.UTF_8));
        }
        return "\"" + ssid + "\"";
    }

    private static String quotePassphrase(String pass, String ssid) {
        // API 25 wpa_supplicant treats quoted bytes literally, so a quote/backslash cannot be
        // escaped in place. Pass the precomputed 64-hex PBKDF2-HMAC-SHA1 PMK instead.
        if (pass.indexOf('"') >= 0 || pass.indexOf('\\') >= 0) {
            String pmk = computeWpaPmkHex(pass, ssid);
            if (pmk.length() != 64) throw new IllegalStateException("Unable to derive WPA PMK");
            return pmk;
        }
        return "\"" + pass + "\"";
    }

    private static String computeWpaPmkHex(String passphrase, String ssid) {
        PBEKeySpec spec = null;
        try {
            SecretKeyFactory kf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1");
            spec = new PBEKeySpec(
                    passphrase.toCharArray(),
                    ssid.getBytes(StandardCharsets.UTF_8),
                    4096,
                    256);
            byte[] pmk = kf.generateSecret(spec).getEncoded();
            if (pmk == null || pmk.length != 32) return "";
            return bytesToHex(pmk);
        } catch (Exception e) {
            Log.w(TAG, "WPA PMK derivation failed");
            return "";
        } finally {
            if (spec != null) spec.clearPassword();
        }
    }

    private static boolean isHex64(String s) {
        return s != null && s.length() == 64 && isHexString(s);
    }

    private static String formatIpv4(int addr) {
        if (addr == 0) return "";
        return ((addr & 0xFF) + "." + ((addr >> 8) & 0xFF) + "." + ((addr >> 16) & 0xFF) + "." + ((addr >> 24) & 0xFF));
    }

    private static boolean isSecured(String capabilities) {
        if (capabilities == null || capabilities.length() == 0) return false;
        String upper = capabilities.toUpperCase(Locale.US);
        return upper.contains("WEP")
                || upper.contains("PSK")
                || upper.contains("EAP")
                || upper.contains("WPA")
                || upper.contains("RSN");
    }

    @SuppressWarnings("deprecation")
    private static boolean isConfigSecured(WifiConfiguration cfg) {
        if (cfg == null) return true;
        try {
            if (cfg.allowedKeyManagement != null) {
                if (cfg.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.WPA_PSK)
                        || cfg.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.WPA_EAP)
                        || cfg.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.IEEE8021X)) {
                    return true;
                }
                if (cfg.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.NONE)) {
                    if (cfg.wepKeys != null) {
                        for (String key : cfg.wepKeys) {
                            if (key != null && key.length() > 0) return true;
                        }
                    }
                    return false;
                }
            }
        } catch (Exception ignored) {
        }
        return true;
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
