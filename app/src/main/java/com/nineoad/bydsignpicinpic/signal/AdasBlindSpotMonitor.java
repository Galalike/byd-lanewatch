package com.nineoad.bydsignpicinpic.signal;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import com.nineoad.bydsignpicinpic.autoservice.AutoserviceClient;
import java.lang.reflect.Method;

/**
 * ADAS Blind Spot Detection (BSD / BSM) monitor for BYD vehicles.
 * Analyzes live hardware register channels from BYD Auto ADAS service (Area 1038):
 *  - Area 1038, Property 1098907692 (ADAS_FL_BLIND_SPOT_ALARM_ACTIVE_SIGNAL_STATUS)
 *  - Area 1038, Property 1098907694 (ADAS_FR_BLIND_SPOT_ALARM_ACTIVE_SIGNAL_STATUS)
 *  - Area 1038, Property 1098907664 (ADAS_RIGHT_RADAR_LCA_WARNINGLEFT)
 *  - Area 1038, Property 1098907666 (ADAS_RIGHT_RADAR_LCA_WARNINGRIGHT)
 *  - Area 1038, Property 1098907680 (ADAS_DOW_WARN_LEFT)
 *  - Area 1038, Property 1098907682 (ADAS_DOW_WARN_RIGHT)
 *
 * NOTE: Area 1000 properties (cluster display/trip registers) and BSD system status
 * (ADAS_BSD_STATE / INSTRUMENT_BLIND_AREA) are NOT active alarms and are excluded
 * to prevent constant false positive flashing on BYD Dolphin / Atto 3 / Seal.
 */
public class AdasBlindSpotMonitor {
    private static final String TAG = "AdasBlindSpot";
    private static final long POLL_INTERVAL_MS = 100L;
    private static final long ALERT_HOLD_MS = 1500L; // Smooth momentary CAN radar pulses

    public interface Callback {
        void onAlertChanged(boolean alertLeft, boolean alertRight);
    }

    private final Context appContext;
    private final Callback callback;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Thread workerThread;
    private volatile boolean running = false;
    private volatile boolean lastLeftAlert = false;
    private volatile boolean lastRightAlert = false;
    private long lastAlertLTimeMs = 0L;
    private long lastAlertRTimeMs = 0L;
    private Object radarDevice;
    private Method radarGetProbesMethod;
    private Method radarGetDistMethod;
    private boolean radarInitAttempted = false;

    public AdasBlindSpotMonitor(Callback callback) {
        this(null, callback);
    }

    public AdasBlindSpotMonitor(Context context, Callback callback) {
        this.appContext = context != null ? context.getApplicationContext() : null;
        this.callback = callback;
    }

    private void ensureRadarDevice() {
        if (radarInitAttempted || appContext == null) return;
        radarInitAttempted = true;
        try {
            Class<?> radarCls = Class.forName("android.hardware.bydauto.radar.BYDAutoRadarDevice");
            Method getInst = radarCls.getMethod("getInstance", Context.class);
            Object dev = getInst.invoke(null, appContext);
            if (dev != null) {
                radarDevice = dev;
                radarGetProbesMethod = radarCls.getMethod("getAllRadarProbeStates");
                try {
                    radarGetDistMethod = radarCls.getMethod("getAllRadarDistance");
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
            radarDevice = null;
        }
    }

    public synchronized void start() {
        if (this.running) return;
        this.running = true;
        this.workerThread = new Thread(this::pollLoop, "adas-bsd-monitor");
        this.workerThread.start();
        Log.i(TAG, "AdasBlindSpotMonitor started");
    }

    public synchronized void stop() {
        this.running = false;
        if (this.workerThread != null) {
            this.workerThread.interrupt();
            this.workerThread = null;
        }
        Log.i(TAG, "AdasBlindSpotMonitor stopped");
    }

    private void pollLoop() {
        while (this.running) {
            try {
                // 1. Check genuine Left Blind Spot Radar & LCA/DOW alarms
                Integer flAlarm = AutoserviceClient.getInt(1038, 1098907692); // ADAS_FL_BLIND_SPOT_ALARM
                Integer lcaL = AutoserviceClient.getInt(1038, 1098907664);    // ADAS_LCA_WARNING_LEFT
                Integer dowL = AutoserviceClient.getInt(1038, 1098907680);    // ADAS_DOW_WARN_LEFT

                boolean rawAlertL = (flAlarm != null && flAlarm > 0 && flAlarm != 65535)
                        || (lcaL != null && lcaL > 0 && lcaL != 65535)
                        || (dowL != null && dowL > 0 && dowL != 65535);

                // 2. Check genuine Right Blind Spot Radar & LCA/DOW alarms
                Integer frAlarm = AutoserviceClient.getInt(1038, 1098907694); // ADAS_FR_BLIND_SPOT_ALARM
                Integer lcaR = AutoserviceClient.getInt(1038, 1098907666);    // ADAS_LCA_WARNING_RIGHT
                Integer dowR = AutoserviceClient.getInt(1038, 1098907682);    // ADAS_DOW_WARN_RIGHT

                boolean rawAlertR = (frAlarm != null && frAlarm > 0 && frAlarm != 65535)
                        || (lcaR != null && lcaR > 0 && lcaR != 65535)
                        || (dowR != null && dowR > 0 && dowR != 65535);

                // 2b. Rear-left (LR=2, L=4) and Rear-right (RR=3, R=5) radar proximity detection
                ensureRadarDevice();
                if (radarDevice != null && radarGetProbesMethod != null) {
                    try {
                        int[] probes = (int[]) radarGetProbesMethod.invoke(radarDevice);
                        if (probes != null && probes.length >= 6) {
                            if ((probes[2] >= 2 && probes[2] <= 4) || (probes[4] >= 2 && probes[4] <= 4)) {
                                rawAlertL = true;
                            }
                            if ((probes[3] >= 2 && probes[3] <= 4) || (probes[5] >= 2 && probes[5] <= 4)) {
                                rawAlertR = true;
                            }
                        }
                        if (radarGetDistMethod != null) {
                            int[] dists = (int[]) radarGetDistMethod.invoke(radarDevice);
                            if (dists != null && dists.length >= 6) {
                                if ((dists[2] >= 10 && dists[2] <= 145) || (dists[4] >= 10 && dists[4] <= 145)) {
                                    rawAlertL = true;
                                }
                                if ((dists[3] >= 10 && dists[3] <= 145) || (dists[5] >= 10 && dists[5] <= 145)) {
                                    rawAlertR = true;
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }

                // 3. Hold smoothing so fast CAN pulse remains steady during the hazard window
                long now = SystemClock.elapsedRealtime();
                if (rawAlertL) {
                    this.lastAlertLTimeMs = now;
                }
                if (rawAlertR) {
                    this.lastAlertRTimeMs = now;
                }

                boolean alertL = (this.lastAlertLTimeMs > 0 && (now - this.lastAlertLTimeMs) < ALERT_HOLD_MS);
                boolean alertR = (this.lastAlertRTimeMs > 0 && (now - this.lastAlertRTimeMs) < ALERT_HOLD_MS);

                if (alertL != this.lastLeftAlert || alertR != this.lastRightAlert) {
                    this.lastLeftAlert = alertL;
                    this.lastRightAlert = alertR;
                    final boolean fL = alertL;
                    final boolean fR = alertR;
                    this.mainHandler.post(() -> {
                        if (callback != null) {
                            callback.onAlertChanged(fL, fR);
                        }
                    });
                }
            } catch (Throwable t) {
                // Ignore transient bus read timeouts
            }

            try {
                Thread.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    public boolean isLeftAlert() {
        return this.lastLeftAlert;
    }

    public boolean isRightAlert() {
        return this.lastRightAlert;
    }

    public boolean isAnyAlert() {
        return this.lastLeftAlert || this.lastRightAlert;
    }
}
