package org.blooddash.car;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

/**
 * Offline-first GPS monitor backed by Android LocationManager.GPS_PROVIDER.
 * Tracks speed, trip distance, elapsed time, average speed and signal loss
 * with safe fallbacks when location permission or GPS hardware is unavailable.
 */
public class GpsMonitor {
    public static final int STATE_DRIVING = 0;
    public static final int STATE_PARKED = 1;
    public static final int STATE_ACQUIRING = 2;
    public static final int STATE_SIGNAL_LOST = 3;
    public static final int STATE_GPS_OFF = 4;

    public interface Listener {
        void onGpsUpdated();
    }

    private static final String TAG = "BloodDash";
    private static final String PREF_FILE = "blood_dash_gps";
    private static final String PREF_LAT_E5 = "last_lat_e5";
    private static final String PREF_LON_E5 = "last_lon_e5";
    private static final float SPEED_NOISE_FLOOR_KMH = 1.5f;
    private static final float MIN_SEGMENT_M = 1.0f;
    private static final float MAX_SEGMENT_M = 5000.0f;
    private static final long SIGNAL_LOSS_TIMEOUT_MS = 10000L;
    private static final long WATCHDOG_INTERVAL_MS = 2000L;
    private static final long MIN_UPDATE_INTERVAL_MS = 1000L;
    private static final long AVG_SPEED_MIN_ELAPSED_MS = 10000L;
    private static final long FRESH_FIX_MAX_AGE_MS = 2000L;
    private static final long COORD_PERSIST_INTERVAL_MS = 60000L;
    private static final double COORD_PERSIST_MIN_MOVE_M = 500.0;

    private final Context context;
    private final SharedPreferences prefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private LocationManager locationManager;
    private Listener listener;

    private boolean started = false;
    private boolean listening = false;
    private boolean released = false;

    private int state = STATE_GPS_OFF;
    private float speedKmh = 0f;
    private float tripKm = 0f;
    private float maxSpeedKmh = 0f;
    private long tripStartElapsedMs = -1L;
    private long priorTripElapsedMs = 0L;
    private boolean tripActive = false;
    private long lastFixElapsedMs = -1L;
    private Location lastLocation = null;
    private double lastPersistedLatitude = 0.0;
    private double lastPersistedLongitude = 0.0;
    private boolean hasPersistedCoords = false;
    private long lastCoordPersistElapsedMs = 0L;
    private boolean locationReceived = false;

    private volatile double latitude = 0.0;
    private volatile double longitude = 0.0;
    private volatile float bearingDeg = -1f;
    private volatile int altitudeM = 0;
    private volatile int satelliteCount = 0;
    private volatile long utcEpochSec = 0L;
    private volatile long utcEpochMs = 0L;
    private volatile float accuracyM = Float.POSITIVE_INFINITY;
    private boolean freshFixPending = false;

    private final GnssStatus.Callback gnssCallback = new GnssStatus.Callback() {
        @Override
        public void onSatelliteStatusChanged(GnssStatus status) {
            if (status == null || released) return;
            int total = status.getSatelliteCount();
            int used = 0;
            for (int i = 0; i < total; i++) {
                try {
                    if (status.usedInFix(i)) used++;
                } catch (Throwable ignored) {
                }
            }
            int next = used > 0 ? used : total;
            if (next != satelliteCount) {
                satelliteCount = next;
                notifyUpdated();
            }
        }
    };

    private final Runnable watchdogRunnable = new Runnable() {
        @Override
        public void run() {
            if (!started || released) return;
            long now = SystemClock.elapsedRealtime();
            if ((state == STATE_DRIVING || state == STATE_PARKED)
                    && lastFixElapsedMs >= 0L
                    && (now - lastFixElapsedMs) > SIGNAL_LOSS_TIMEOUT_MS) {
                state = STATE_SIGNAL_LOST;
                speedKmh = 0f;
                clearFixTimestamp();
                notifyUpdated();
            }
            mainHandler.postDelayed(this, WATCHDOG_INTERVAL_MS);
        }
    };

    private final LocationListener locationListener = new LocationListener() {
        @Override
        public void onLocationChanged(Location location) {
            if (location == null || released) return;
            handleLocation(location);
        }

        @Override
        public void onStatusChanged(String provider, int status, Bundle extras) {
        }

        @Override
        public void onProviderEnabled(String provider) {
            if (!LocationManager.GPS_PROVIDER.equals(provider) || !started || released) return;
            lastFixElapsedMs = -1L;
            state = STATE_ACQUIRING;
            speedKmh = 0f;
            notifyUpdated();
        }

        @Override
        public void onProviderDisabled(String provider) {
            if (!LocationManager.GPS_PROVIDER.equals(provider) || released) return;
            state = STATE_GPS_OFF;
            speedKmh = 0f;
            clearFixTimestamp();
            notifyUpdated();
        }
    };

    public GpsMonitor(Context context) {
        this.context = context.getApplicationContext();
        this.prefs = this.context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE);
        // Restore last valid coordinates so solar twilight works immediately in a garage at cold boot.
        int latE5 = prefs.getInt(PREF_LAT_E5, 0);
        int lonE5 = prefs.getInt(PREF_LON_E5, 0);
        if (latE5 != 0 || lonE5 != 0) {
            latitude = latE5 / 100000.0;
            longitude = lonE5 / 100000.0;
            lastPersistedLatitude = latitude;
            lastPersistedLongitude = longitude;
            hasPersistedCoords = true;
        }
        lastCoordPersistElapsedMs = SystemClock.elapsedRealtime();
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public boolean hasLocationPermission() {
        return hasFineLocationPermission();
    }

    public void start() {
        if (released) return;
        started = true;

        if (!hasFineLocationPermission()) {
            state = STATE_GPS_OFF;
            speedKmh = 0f;
            clearFixTimestamp();
            notifyUpdated();
            return;
        }

        if (locationManager == null) {
            locationManager = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
        }
        if (locationManager == null) {
            state = STATE_GPS_OFF;
            speedKmh = 0f;
            clearFixTimestamp();
            notifyUpdated();
            return;
        }

        if (listening) {
            boolean providerEnabled = false;
            try {
                providerEnabled = locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER);
            } catch (Exception e) {
                Log.w(TAG, "Unable to query GPS provider state: " + e.getMessage());
            }
            if (!providerEnabled && state != STATE_GPS_OFF) {
                state = STATE_GPS_OFF;
                speedKmh = 0f;
                clearFixTimestamp();
                notifyUpdated();
            } else if (providerEnabled && state == STATE_GPS_OFF) {
                state = STATE_ACQUIRING;
                speedKmh = 0f;
                notifyUpdated();
            }
            return;
        }

        boolean gpsEnabled = false;
        try {
            gpsEnabled = locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER);
        } catch (Exception e) {
            Log.w(TAG, "Unable to query GPS provider state: " + e.getMessage());
        }

        state = gpsEnabled ? STATE_ACQUIRING : STATE_GPS_OFF;
        speedKmh = 0f;
        if (!gpsEnabled) {
            clearFixTimestamp();
        }
        try {
            locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    MIN_UPDATE_INTERVAL_MS,
                    0f,
                    locationListener,
                    Looper.getMainLooper()
            );
            listening = true;
            try {
                locationManager.registerGnssStatusCallback(gnssCallback, mainHandler);
            } catch (Exception e) {
                Log.w(TAG, "Unable to register GNSS status callback: " + e.getMessage());
            }
        } catch (SecurityException e) {
            state = STATE_GPS_OFF;
            clearFixTimestamp();
            Log.w(TAG, "GPS permission denied: " + e.getMessage());
            notifyUpdated();
            return;
        } catch (Exception e) {
            state = STATE_GPS_OFF;
            clearFixTimestamp();
            Log.w(TAG, "Unable to request GPS updates: " + e.getMessage());
            notifyUpdated();
            return;
        }

        mainHandler.removeCallbacks(watchdogRunnable);
        mainHandler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS);
        notifyUpdated();
    }

    private void handleLocation(Location location) {
        long now = SystemClock.elapsedRealtime();
        long dtMs = lastFixElapsedMs >= 0L ? (now - lastFixElapsedMs) : 0L;
        lastFixElapsedMs = now;

        float deltaM = 0f;
        if (lastLocation != null) {
            float d = lastLocation.distanceTo(location);
            if (!Float.isNaN(d) && d >= 0f && d < MAX_SEGMENT_M) {
                deltaM = d;
            }
        }

        float kmh;
        if (location.hasSpeed()) {
            kmh = location.getSpeed() * 3.6f;
        } else if (lastLocation != null && dtMs >= 500L && dtMs <= SIGNAL_LOSS_TIMEOUT_MS) {
            kmh = (deltaM / (dtMs / 1000.0f)) * 3.6f;
        } else {
            kmh = 0f;
        }

        if (Float.isNaN(kmh) || kmh < SPEED_NOISE_FLOOR_KMH) {
            speedKmh = 0f;
            state = STATE_PARKED;
        } else {
            speedKmh = kmh;
            state = STATE_DRIVING;
            if (kmh > maxSpeedKmh) {
                maxSpeedKmh = kmh;
            }
            if (!tripActive || tripStartElapsedMs < 0L) {
                priorTripElapsedMs = 0L;
                tripStartElapsedMs = now;
                tripActive = true;
            }
            if (deltaM >= MIN_SEGMENT_M) {
                tripKm += deltaM / 1000.0f;
            }
        }

        latitude = location.getLatitude();
        longitude = location.getLongitude();
        locationReceived = true;
        persistCoordinates(false);
        bearingDeg = location.hasBearing() ? location.getBearing() : -1f;
        if (bearingDeg >= 360f) {
            bearingDeg = bearingDeg % 360f;
        }
        altitudeM = location.hasAltitude() ? (int) Math.round(location.getAltitude()) : 0;
        accuracyM = location.hasAccuracy() ? location.getAccuracy() : Float.POSITIVE_INFINITY;
        Bundle extras = location.getExtras();
        int extraSatellites = extras != null ? extras.getInt("satellites", 0) : 0;
        if (extraSatellites > 0) {
            satelliteCount = extraSatellites;
        }
        utcEpochMs = location.getTime();
        utcEpochSec = utcEpochMs / 1000L;
        freshFixPending = true;

        lastLocation = location;
        notifyUpdated();
        freshFixPending = false;
    }

    public void resetTrip() {
        tripKm = 0f;
        maxSpeedKmh = 0f;
        tripStartElapsedMs = -1L;
        priorTripElapsedMs = 0L;
        tripActive = false;
        lastLocation = null;
        notifyUpdated();
    }

    /** Restores persisted active trip stats after ACC sleep / cold boot. */
    public void restoreTripState(float km, long elapsedMs, int maxKmh) {
        tripKm = Math.max(0f, km);
        priorTripElapsedMs = Math.max(0L, elapsedMs);
        tripStartElapsedMs = SystemClock.elapsedRealtime();
        tripActive = (km > 0f || elapsedMs > 0L);
        maxSpeedKmh = Math.max(0f, (float) Math.max(0, maxKmh));
        lastLocation = null;
        notifyUpdated();
    }

    public void release() {
        if (locationReceived || hasPersistedCoords) {
            persistCoordinates(true);
        }
        released = true;
        started = false;
        listening = false;
        mainHandler.removeCallbacks(watchdogRunnable);
        if (locationManager != null) {
            try {
                locationManager.removeUpdates(locationListener);
            } catch (Exception ignored) {
            }
            try {
                locationManager.unregisterGnssStatusCallback(gnssCallback);
            } catch (Exception ignored) {
            }
            locationManager = null;
        }
        listener = null;
    }

    public int getState() {
        return state;
    }

    public float getSpeedKmh() {
        return speedKmh;
    }

    public float getTripKm() {
        return tripKm;
    }

    public int getTripMinutes() {
        long elapsedMs = totalTripElapsedMs();
        return (int) (elapsedMs / 60000L);
    }

    public long getTripElapsedMs() {
        return totalTripElapsedMs();
    }

    public int getAvgSpeedKmh() {
        if (!tripActive || tripStartElapsedMs < 0L) return 0;
        long elapsedMs = totalTripElapsedMs();
        if (elapsedMs < AVG_SPEED_MIN_ELAPSED_MS) {
            return state == STATE_DRIVING ? Math.round(speedKmh) : 0;
        }
        float hours = elapsedMs / 3600000.0f;
        return Math.round(tripKm / hours);
    }

    public int getMaxSpeedKmh() {
        return Math.round(Math.max(0f, maxSpeedKmh));
    }

    public long getTripStartEpochSec() {
        if (!tripActive || tripStartElapsedMs < 0L) return 0L;
        long elapsedMs = totalTripElapsedMs();
        return Math.max(0L, System.currentTimeMillis() - elapsedMs) / 1000L;
    }

    public int getLatE5() {
        return (int) Math.round(latitude * 100000.0);
    }

    public int getLonE5() {
        return (int) Math.round(longitude * 100000.0);
    }

    public int getHeadingDeg() {
        if (bearingDeg < 0f || Float.isNaN(bearingDeg)) return -1;
        int heading = Math.round(bearingDeg);
        if (heading >= 360) heading = heading % 360;
        return heading;
    }

    public int getAltitudeM() {
        return altitudeM;
    }

    public int getSatellites() {
        return satelliteCount;
    }

    public long getUtcEpochSec() {
        return utcEpochSec;
    }

    public long getUtcEpochMs() {
        return utcEpochMs;
    }

    /** True only during a freshly received location fix callback, never on GNSS status or watchdog ticks. */
    public boolean isFreshFix() {
        if (!freshFixPending) return false;
        if (state != STATE_DRIVING && state != STATE_PARKED) return false;
        if (lastFixElapsedMs < 0L) return false;
        return (SystemClock.elapsedRealtime() - lastFixElapsedMs) < FRESH_FIX_MAX_AGE_MS;
    }

    private void clearFixTimestamp() {
        accuracyM = Float.POSITIVE_INFINITY;
        utcEpochSec = 0L;
        utcEpochMs = 0L;
        freshFixPending = false;
    }

    public float getAccuracyM() {
        return accuracyM;
    }

    public boolean isGpsProviderEnabled() {
        try {
            if (locationManager == null) {
                locationManager = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
            }
            return locationManager != null
                    && locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private long totalTripElapsedMs() {
        if (!tripActive || tripStartElapsedMs < 0L) return 0L;
        return priorTripElapsedMs + Math.max(0L, tripReferenceElapsedMs() - tripStartElapsedMs);
    }

    private void persistCoordinates(boolean force) {
        long now = SystemClock.elapsedRealtime();
        double moved = hasPersistedCoords
                ? approxDistanceMeters(lastPersistedLatitude, lastPersistedLongitude, latitude, longitude)
                : Double.POSITIVE_INFINITY;
        boolean due = lastCoordPersistElapsedMs <= 0L
                || (now - lastCoordPersistElapsedMs) >= COORD_PERSIST_INTERVAL_MS;
        if (!force && moved <= COORD_PERSIST_MIN_MOVE_M && !due) {
            return;
        }
        int latE5 = (int) Math.round(latitude * 100000.0);
        int lonE5 = (int) Math.round(longitude * 100000.0);
        try {
            prefs.edit()
                    .putInt(PREF_LAT_E5, latE5)
                    .putInt(PREF_LON_E5, lonE5)
                    .apply();
            lastPersistedLatitude = latitude;
            lastPersistedLongitude = longitude;
            hasPersistedCoords = true;
            lastCoordPersistElapsedMs = now;
        } catch (Throwable ignored) {
        }
    }

    private static double approxDistanceMeters(double lat1, double lon1, double lat2, double lon2) {
        double dLat = (lat2 - lat1) * 111320.0;
        double dLon = (lon2 - lon1) * 111320.0 * Math.cos(Math.toRadians((lat1 + lat2) * 0.5));
        return Math.sqrt(dLat * dLat + dLon * dLon);
    }

    private long tripReferenceElapsedMs() {
        if (state == STATE_SIGNAL_LOST && lastFixElapsedMs >= 0L) {
            return lastFixElapsedMs;
        }
        return SystemClock.elapsedRealtime();
    }

    private boolean hasFineLocationPermission() {
        try {
            return context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void notifyUpdated() {
        Listener l = listener;
        if (l != null) {
            l.onGpsUpdated();
        }
    }
}
