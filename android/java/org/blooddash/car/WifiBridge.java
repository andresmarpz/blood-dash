package org.blooddash.car;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.wifi.ScanResult;
import android.net.wifi.SupplicantState;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.provider.Settings;
import android.util.Log;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Thin API 25 WifiManager adapter that reads connection state, deduplicates
 * nearby/saved networks (top 4), and forwards enable/scan/connect actions.
 */
public class WifiBridge {
    public static final int MAX_NETWORKS = 4;

    public interface Listener {
        void onWifiStateChanged();
    }

    private static final String TAG = "BloodDash";
    private static final String UNKNOWN_SSID = "<unknown ssid>";

    private static final class NetworkEntry {
        String ssid;
        int rssi;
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
    private int connectedIdx = -1;
    private final NetworkEntry[] entries = new NetworkEntry[MAX_NETWORKS];

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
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

    public int getConnectedIdx() {
        return connectedIdx;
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

    public void connectNetwork(int idx) {
        if (wifiManager == null || idx < 0 || idx >= scanCount) return;
        NetworkEntry entry = entries[idx];
        if (entry == null || entry.ssid == null || entry.ssid.length() == 0) return;

        try {
            if (entry.saved && entry.netId != -1) {
                wifiManager.disconnect();
                wifiManager.enableNetwork(entry.netId, true);
                wifiManager.reconnect();
            } else if (!entry.secured) {
                WifiConfiguration cfg = new WifiConfiguration();
                cfg.SSID = "\"" + entry.ssid + "\"";
                cfg.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE);
                int netId = wifiManager.addNetwork(cfg);
                if (netId != -1) {
                    wifiManager.disconnect();
                    wifiManager.enableNetwork(netId, true);
                    wifiManager.reconnect();
                } else {
                    openWifiSettings();
                }
            } else {
                openWifiSettings();
            }
        } catch (Exception e) {
            Log.w(TAG, "connectNetwork(" + idx + ") failed: " + e.getMessage());
            openWifiSettings();
        }
        refreshState(true);
    }

    private void openWifiSettings() {
        try {
            Intent intent = new Intent(Settings.ACTION_WIFI_SETTINGS);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (Exception e) {
            Log.w(TAG, "Unable to open Android Wi-Fi settings: " + e.getMessage());
        }
    }

    @SuppressWarnings("deprecation")
    private void refreshState(boolean onlyIfChanged) {
        boolean nextEnabled = false;
        boolean nextConnected = false;
        int nextSignal = 0;
        String nextSsid = "";
        int nextCount = 0;
        int nextSavedMask = 0;
        int nextConnIdx = -1;
        String[] nextSsids = new String[]{"", "", "", ""};
        NetworkEntry[] nextEntries = new NetworkEntry[MAX_NETWORKS];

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
                        }
                    }
                } catch (Exception e) {
                    Log.w(TAG, "getConnectionInfo() failed: " + e.getMessage());
                }

                Map<String, Integer> savedIds = new HashMap<String, Integer>();
                try {
                    List<WifiConfiguration> configured = wifiManager.getConfiguredNetworks();
                    if (configured != null) {
                        for (WifiConfiguration cfg : configured) {
                            if (cfg == null) continue;
                            String ssid = cleanSsid(cfg.SSID);
                            if (ssid.length() == 0) continue;
                            if (!savedIds.containsKey(ssid)) {
                                savedIds.put(ssid, cfg.networkId);
                            }
                        }
                    }
                } catch (Exception e) {
                    Log.w(TAG, "getConfiguredNetworks() failed: " + e.getMessage());
                }

                Map<String, NetworkEntry> bySsid = new HashMap<String, NetworkEntry>();
                try {
                    List<ScanResult> results = wifiManager.getScanResults();
                    if (results != null) {
                        for (ScanResult sr : results) {
                            if (sr == null) continue;
                            String ssid = cleanSsid(sr.SSID);
                            if (ssid.length() == 0) continue;
                            boolean sec = isSecured(sr.capabilities);
                            Integer netId = savedIds.get(ssid);
                            NetworkEntry existing = bySsid.get(ssid);
                            if (existing == null) {
                                NetworkEntry ne = new NetworkEntry();
                                ne.ssid = ssid;
                                ne.rssi = sr.level;
                                ne.netId = netId != null ? netId : -1;
                                ne.saved = netId != null;
                                ne.connected = nextConnected && ssid.equals(nextSsid);
                                ne.secured = sec;
                                bySsid.put(ssid, ne);
                            } else if (sr.level > existing.rssi) {
                                existing.rssi = sr.level;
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
                        ne.rssi = (nextConnected && ssid.equals(nextSsid)) ? infoRssi : -100;
                        ne.netId = saved.getValue();
                        ne.saved = true;
                        ne.connected = nextConnected && ssid.equals(nextSsid);
                        ne.secured = true;
                        bySsid.put(ssid, ne);
                    }
                }

                // Emulator fallback: report real connected SSID (e.g. AndroidWifi) even when scan returns empty.
                if (nextConnected && nextSsid.length() > 0 && !bySsid.containsKey(nextSsid)) {
                    NetworkEntry ne = new NetworkEntry();
                    ne.ssid = nextSsid;
                    ne.rssi = infoRssi;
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
                    if (ne.saved) nextSavedMask |= (1 << i);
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
                || nextConnIdx != connectedIdx
                || !Arrays.equals(nextSsids, scanSsids);

        enabled = nextEnabled;
        connected = nextConnected;
        signalLevel = nextSignal;
        currentSsid = nextSsid;
        scanCount = nextCount;
        savedMask = nextSavedMask;
        connectedIdx = nextConnIdx;
        for (int i = 0; i < MAX_NETWORKS; i++) {
            scanSsids[i] = nextSsids[i];
            entries[i] = nextEntries[i];
        }

        if ((!onlyIfChanged || changed) && listener != null) {
            listener.onWifiStateChanged();
        }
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

    private static String cleanSsid(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.length() >= 2 && s.charAt(0) == '"' && s.charAt(s.length() - 1) == '"') {
            s = s.substring(1, s.length() - 1);
        }
        if (s.length() == 0 || UNKNOWN_SSID.equalsIgnoreCase(s)) {
            return "";
        }
        return s;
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

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
