package org.telegram.ui.eve.auth;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.ui.Components.ForegroundDetector;

import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Free-tier-safe student presence manager:
 *  - Sends immediate POST /api/users/presence on foreground transition
 *  - Refreshes at most once every 2 minutes (120s) while foregrounded against 180s D1 lease
 *  - Sends immediate DELETE /api/users/presence on background transition
 */
public final class EvePresenceManager {

    public static final long PRESENCE_HEARTBEAT_INTERVAL_MS = 120_000L;
    public static final long MIN_FOREGROUND_BURST_DEBOUNCE_MS = 3_000L;

    public interface Transport {
        String resolveToken();
        void postPresence(String token, String sessionId) throws Exception;
        void deletePresence(String token, String sessionId) throws Exception;
    }

    public interface Clock {
        long elapsedRealtimeMs();
    }

    private static final EvePresenceManager INSTANCE = new EvePresenceManager();

    public static EvePresenceManager getInstance() {
        return INSTANCE;
    }

    private final Object lock = new Object();
    private final String sessionId = UUID.randomUUID().toString();
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Clock clock;
    private final Transport transport;

    private boolean listenerAttached;
    private boolean foreground;
    private long lastHeartbeatElapsedMs = -PRESENCE_HEARTBEAT_INTERVAL_MS;
    private Runnable scheduledBeatRunnable;

    private EvePresenceManager() {
        this(
                SystemClock::elapsedRealtime,
                new Transport() {
                    private final EveBackendClient client = new EveBackendClient();

                    @Override
                    public String resolveToken() {
                        return EveAuthManager.getInstance().resolveUsableTokenSync(false);
                    }

                    @Override
                    public void postPresence(String token, String sid) throws Exception {
                        client.sendUserPresence(token, sid);
                    }

                    @Override
                    public void deletePresence(String token, String sid) throws Exception {
                        client.deleteUserPresence(token, sid);
                    }
                }
        );
    }

    // Package-visible / test constructor for JVM unit tests
    public EvePresenceManager(Clock clock, Transport transport) {
        this.clock = clock != null ? clock : SystemClock::elapsedRealtime;
        this.transport = transport;
    }

    public String getSessionId() {
        return sessionId;
    }

    public boolean isForeground() {
        synchronized (lock) {
            return foreground;
        }
    }

    public void attach() {
        try {
            if (ApplicationLoader.applicationContext == null) {
                return;
            }
            ForegroundDetector detector = ForegroundDetector.getInstance();
            if (detector == null) {
                return;
            }
            synchronized (lock) {
                if (listenerAttached) {
                    return;
                }
                listenerAttached = true;
            }
            detector.addListener(new ForegroundDetector.Listener() {
                @Override
                public void onBecameForeground() {
                    handleBecameForeground();
                }

                @Override
                public void onBecameBackground() {
                    handleBecameBackground();
                }
            });
            if (detector.isForeground()) {
                handleBecameForeground();
            }
        } catch (Throwable t) {
            FileLog.e(t);
        }
    }

    public void handleBecameForeground() {
        synchronized (lock) {
            foreground = true;
        }
        sendHeartbeatIfNeeded(true);
        scheduleNextBeat();
    }

    public void handleBecameBackground() {
        synchronized (lock) {
            foreground = false;
        }
        cancelScheduledBeat();
        dispatchDeletePresence();
    }

    /**
     * Called right after login or cloud sync completes while app is foregrounded.
     */
    public void triggerPresenceIfForeground() {
        boolean isFg;
        synchronized (lock) {
            isFg = foreground;
            if (!isFg) {
                ForegroundDetector detector = ForegroundDetector.getInstance();
                if (detector != null && detector.isForeground()) {
                    foreground = true;
                    isFg = true;
                }
            }
        }
        if (isFg) {
            sendHeartbeatIfNeeded(true);
            scheduleNextBeat();
        }
    }

    /**
     * Pure deterministic check for whether a periodic foreground tick should send now.
     */
    public boolean shouldSendForegroundHeartbeat(boolean immediateTransition, long nowElapsedMs) {
        synchronized (lock) {
            if (!foreground) {
                return false;
            }
            long delta = nowElapsedMs - lastHeartbeatElapsedMs;
            if (immediateTransition) {
                return lastHeartbeatElapsedMs <= 0L || delta >= MIN_FOREGROUND_BURST_DEBOUNCE_MS;
            }
            return delta >= PRESENCE_HEARTBEAT_INTERVAL_MS;
        }
    }

    public void sendHeartbeatIfNeeded(boolean immediateTransition) {
        long now = clock.elapsedRealtimeMs();
        if (!shouldSendForegroundHeartbeat(immediateTransition, now)) {
            return;
        }
        synchronized (lock) {
            lastHeartbeatElapsedMs = now;
        }
        executor.execute(() -> {
            try {
                String token = transport != null ? transport.resolveToken() : null;
                if (TextUtils.isEmpty(token)) {
                    return;
                }
                transport.postPresence(token, sessionId);
            } catch (Throwable ignored) {
            }
        });
    }

    public void dispatchDeletePresence() {
        executor.execute(() -> {
            try {
                String token = transport != null ? transport.resolveToken() : null;
                if (TextUtils.isEmpty(token)) {
                    return;
                }
                transport.deletePresence(token, sessionId);
            } catch (Throwable ignored) {
            }
        });
    }

    private void scheduleNextBeat() {
        try {
            cancelScheduledBeat();
            synchronized (lock) {
                if (!foreground) {
                    return;
                }
                scheduledBeatRunnable = () -> {
                    synchronized (lock) {
                        if (!foreground) {
                            return;
                        }
                    }
                    sendHeartbeatIfNeeded(false);
                    scheduleNextBeat();
                };
                mainHandler.postDelayed(scheduledBeatRunnable, PRESENCE_HEARTBEAT_INTERVAL_MS);
            }
        } catch (Throwable ignored) {
        }
    }

    private void cancelScheduledBeat() {
        try {
            synchronized (lock) {
                if (scheduledBeatRunnable != null) {
                    mainHandler.removeCallbacks(scheduledBeatRunnable);
                    scheduledBeatRunnable = null;
                }
            }
        } catch (Throwable ignored) {
        }
    }
}
