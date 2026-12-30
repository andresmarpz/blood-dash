package org.blooddash.car;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.media.MediaDescription;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.SystemClock;
import android.util.Log;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Thin Android MediaSessionManager bridge for local media apps (SmartTube,
 * Spotify, YouTube). Only queries active sessions when notification listener
 * access is granted; Media source arbitration stays in Blood.
 */
public class MediaSessionBridge {
    private static final String TAG = "BloodDash";

    public interface Listener {
        void onMediaSessionChanged();
    }

    private final Context context;
    private final MediaSessionManager sessionManager;
    private final ComponentName listenerComponent;
    private final Map<String, String> appLabels = new HashMap<String, String>();

    private Listener listener;
    private boolean listenerRegistered = false;
    private MediaSessionManager.OnActiveSessionsChangedListener sessionsListener;

    private MediaController activeController;
    private boolean active = false;
    private boolean playing = false;
    private String appName = "";
    private String title = "";
    private String artist = "";
    private int elapsedSec = 0;
    private int durationSec = 0;

    public MediaSessionBridge(Context context) {
        this.context = context.getApplicationContext();
        this.sessionManager = (MediaSessionManager) this.context.getSystemService(Context.MEDIA_SESSION_SERVICE);
        this.listenerComponent = new ComponentName(this.context, NotificationBridge.class);
    }

    public synchronized void setListener(Listener listener) {
        this.listener = listener;
    }

    public synchronized void start() {
        refreshLocked(true);
    }

    public synchronized void stop() {
        removeSessionsListenerLocked();
        resetStateLocked();
        listener = null;
    }

    /** Refreshes active session snapshot; safe to call on ticks even without permission. */
    public synchronized void refresh() {
        refreshLocked(false);
    }

    private void refreshLocked(boolean forceNotify) {
        if (!NotificationBridge.isAccessEnabled(context)) {
            boolean changed = resetStateLocked();
            if (changed || forceNotify) notifyListener();
            return;
        }
        ensureSessionsListenerLocked();
        if (sessionManager == null) {
            boolean changed = resetStateLocked();
            if (changed || forceNotify) notifyListener();
            return;
        }
        try {
            List<MediaController> controllers = sessionManager.getActiveSessions(listenerComponent);
            boolean changed = applyControllersLocked(controllers);
            if (changed || forceNotify) notifyListener();
        } catch (SecurityException e) {
            boolean changed = resetStateLocked();
            if (changed || forceNotify) notifyListener();
        } catch (Throwable t) {
            Log.w(TAG, "MediaSession query failed: " + t.getMessage());
            boolean changed = resetStateLocked();
            if (changed || forceNotify) notifyListener();
        }
    }

    private void ensureSessionsListenerLocked() {
        if (listenerRegistered || sessionManager == null) return;
        try {
            if (sessionsListener == null) {
                sessionsListener = new MediaSessionManager.OnActiveSessionsChangedListener() {
                    @Override
                    public void onActiveSessionsChanged(List<MediaController> controllers) {
                        boolean changed;
                        synchronized (MediaSessionBridge.this) {
                            changed = applyControllersLocked(controllers);
                        }
                        if (changed) notifyListener();
                    }
                };
            }
            sessionManager.addOnActiveSessionsChangedListener(sessionsListener, listenerComponent);
            listenerRegistered = true;
        } catch (SecurityException e) {
            listenerRegistered = false;
        } catch (Throwable t) {
            Log.w(TAG, "Unable to register media session listener: " + t.getMessage());
            listenerRegistered = false;
        }
    }

    private void removeSessionsListenerLocked() {
        if (!listenerRegistered || sessionManager == null || sessionsListener == null) {
            listenerRegistered = false;
            return;
        }
        try {
            sessionManager.removeOnActiveSessionsChangedListener(sessionsListener);
        } catch (Throwable ignored) {
        }
        listenerRegistered = false;
    }

    private void notifyListener() {
        Listener l = listener;
        if (l == null) return;
        try {
            l.onMediaSessionChanged();
        } catch (Throwable ignored) {
        }
    }

    private boolean resetStateLocked() {
        boolean changed = active || playing || title.length() > 0 || artist.length() > 0
                || appName.length() > 0 || elapsedSec != 0 || durationSec != 0
                || activeController != null;
        activeController = null;
        active = false;
        playing = false;
        appName = "";
        title = "";
        artist = "";
        elapsedSec = 0;
        durationSec = 0;
        return changed;
    }

    private boolean applyControllersLocked(List<MediaController> controllers) {
        MediaController chosen = null;
        MediaMetadata chosenMeta = null;
        PlaybackState chosenState = null;

        if (controllers != null) {
            for (MediaController c : controllers) {
                if (c == null) continue;
                try {
                    PlaybackState ps = c.getPlaybackState();
                    MediaMetadata md = c.getMetadata();
                    if (ps != null && ps.getState() == PlaybackState.STATE_PLAYING && hasSessionInfo(md, ps)) {
                        chosen = c;
                        chosenMeta = md;
                        chosenState = ps;
                        break;
                    }
                } catch (Throwable ignored) {
                }
            }
            if (chosen == null) {
                for (MediaController c : controllers) {
                    if (c == null) continue;
                    try {
                        PlaybackState ps = c.getPlaybackState();
                        MediaMetadata md = c.getMetadata();
                        if (hasSessionInfo(md, ps)) {
                            chosen = c;
                            chosenMeta = md;
                            chosenState = ps;
                            break;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        boolean nextActive = chosen != null;
        boolean nextPlaying = false;
        String nextApp = "";
        String nextTitle = "";
        String nextArtist = "";
        int nextElapsed = 0;
        int nextDuration = 0;

        if (chosen != null) {
            try {
                String pkg = chosen.getPackageName();
                nextApp = appLabelFor(pkg);
            } catch (Throwable ignored) {
            }
            if (chosenState != null) {
                nextPlaying = chosenState.getState() == PlaybackState.STATE_PLAYING;
                long posMs = chosenState.getPosition();
                if (nextPlaying) {
                    float speed = chosenState.getPlaybackSpeed();
                    if (!(speed > 0f)) speed = 1f;
                    long updatedAt = chosenState.getLastPositionUpdateTime();
                    long now = SystemClock.elapsedRealtime();
                    if (updatedAt > 0L && now > updatedAt) {
                        posMs += (long) ((now - updatedAt) * speed);
                    }
                }
                if (posMs > 0L) nextElapsed = (int) (posMs / 1000L);
            }
            if (chosenMeta != null) {
                String t = chosenMeta.getString(MediaMetadata.METADATA_KEY_TITLE);
                String a = chosenMeta.getString(MediaMetadata.METADATA_KEY_ARTIST);
                try {
                    MediaDescription desc = chosenMeta.getDescription();
                    if (desc != null) {
                        if (t == null || t.length() == 0) {
                            CharSequence dt = desc.getTitle();
                            if (dt != null) t = dt.toString();
                        }
                        if (a == null || a.length() == 0) {
                            CharSequence ds = desc.getSubtitle();
                            if (ds != null) a = ds.toString();
                        }
                    }
                } catch (Throwable ignored) {
                }
                if (t != null) nextTitle = t;
                if (a != null) nextArtist = a;
                long durMs = chosenMeta.getLong(MediaMetadata.METADATA_KEY_DURATION);
                if (durMs > 0L) nextDuration = (int) (durMs / 1000L);
            }
            if (nextTitle.length() == 0) nextTitle = nextApp;
        }

        boolean changed = active != nextActive
                || playing != nextPlaying
                || elapsedSec != nextElapsed
                || durationSec != nextDuration
                || !title.equals(nextTitle)
                || !artist.equals(nextArtist)
                || !appName.equals(nextApp);

        activeController = chosen;
        active = nextActive;
        playing = nextPlaying;
        appName = nextApp;
        title = nextTitle;
        artist = nextArtist;
        elapsedSec = nextElapsed;
        durationSec = nextDuration;
        return changed;
    }

    private static boolean hasSessionInfo(MediaMetadata md, PlaybackState ps) {
        if (ps != null) {
            int st = ps.getState();
            if (st == PlaybackState.STATE_PLAYING
                    || st == PlaybackState.STATE_PAUSED
                    || st == PlaybackState.STATE_BUFFERING
                    || st == PlaybackState.STATE_CONNECTING) {
                return true;
            }
        }
        if (md != null) {
            String t = md.getString(MediaMetadata.METADATA_KEY_TITLE);
            if (t != null && t.length() > 0) return true;
        }
        return false;
    }

    public synchronized boolean isActive() { return active; }
    public synchronized boolean isPlaying() { return playing; }
    public synchronized String getAppName() { return appName; }
    public synchronized String getTitle() { return title; }
    public synchronized String getArtist() { return artist; }
    public synchronized int getElapsedSec() { return elapsedSec; }
    public synchronized int getDurationSec() { return durationSec; }

    public synchronized boolean playPause() {
        MediaController c = activeController;
        if (c == null) return false;
        try {
            MediaController.TransportControls tc = c.getTransportControls();
            if (tc == null) return false;
            if (playing) {
                tc.pause();
            } else {
                tc.play();
            }
            playing = !playing;
            notifyListener();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Media playPause failed: " + t.getMessage());
            return false;
        }
    }

    public synchronized boolean next() {
        MediaController c = activeController;
        if (c == null) return false;
        try {
            MediaController.TransportControls tc = c.getTransportControls();
            if (tc == null) return false;
            tc.skipToNext();
            notifyListener();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public synchronized boolean prev() {
        MediaController c = activeController;
        if (c == null) return false;
        try {
            MediaController.TransportControls tc = c.getTransportControls();
            if (tc == null) return false;
            tc.skipToPrevious();
            notifyListener();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private String appLabelFor(String pkg) {
        if (pkg == null || pkg.length() == 0) return "Media";
        synchronized (appLabels) {
            String cached = appLabels.get(pkg);
            if (cached != null) return cached;
        }
        String label = pkg;
        try {
            PackageManager pm = context.getPackageManager();
            ApplicationInfo info = pm.getApplicationInfo(pkg, 0);
            CharSequence cs = pm.getApplicationLabel(info);
            if (cs != null && cs.length() > 0) label = cs.toString();
        } catch (Throwable ignored) {
        }
        synchronized (appLabels) {
            appLabels.put(pkg, label);
        }
        return label;
    }
}
