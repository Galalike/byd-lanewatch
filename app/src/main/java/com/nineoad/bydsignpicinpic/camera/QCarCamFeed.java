package com.nineoad.bydsignpicinpic.camera;

import android.os.Build;
import android.util.Log;
import android.view.Surface;

import java.io.File;
import java.util.Locale;

/**
 * Qualcomm AIS / QCarCam backend for BYD DiLink 5.0 (Snapdragon SA8155P, e.g. Sealion 7).
 * Loads libqcarcam_lanewatch.so which dynamically resolves /vendor/lib64/libais_client.so.
 */
public final class QCarCamFeed {
    private static final String TAG = "QCarCamFeed";
    private static final String AIS_CLIENT_PATH = "/vendor/lib64/libais_client.so";
    private static volatile Boolean sSupported;
    private static volatile boolean sLibLoaded = false;

    private long nativeHandle = 0L;

    private static native boolean nativeIsSupported();
    private static native long nativeStart(int camId, Surface surface);
    private static native void nativeSetFps(long handle, int fps);
    private static native void nativeStop(long handle);

    private static boolean ensureLibLoaded() {
        if (sLibLoaded) return true;
        try {
            System.loadLibrary("qcarcam_lanewatch");
            sLibLoaded = true;
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Failed to load qcarcam_lanewatch: " + t);
            return false;
        }
    }

    public static boolean isSupported() {
        Boolean cached = sSupported;
        if (cached != null) return cached;
        boolean supported = false;
        try {
            if (new File(AIS_CLIENT_PATH).exists() && ensureLibLoaded()) {
                supported = nativeIsSupported();
            }
        } catch (Throwable t) {
            Log.w(TAG, "isSupported check failed: " + t);
        }
        sSupported = supported;
        return supported;
    }

    /**
     * Maps logical BYD 4-channel slot index (1=Rear, 2=Left, 3=Right, 4=Front)
     * to physical DiLink 5.0 QCarCam input IDs.
     */
    public static int mapSlotToQCarCamId(int slotIdx) {
        String id = (Build.MODEL + " " + Build.PRODUCT + " " + Build.DEVICE).toLowerCase(Locale.US);
        boolean isShark = id.contains("shark") || id.contains("dmo");
        if (isShark) {
            switch (slotIdx) {
                case 1: return 5; // Rear
                case 2: return 4; // Left
                case 3: return 9; // Right
                case 4: return 8; // Front
                default: return 5;
            }
        }
        // Sealion 7 & standard DiLink 5.0: Front=0, Right=1, Rear=2, Left=3
        switch (slotIdx) {
            case 1: return 2; // Rear (Digital Rearview Mirror)
            case 2: return 3; // Left
            case 3: return 1; // Right
            case 4: return 0; // Front
            default: return 2;
        }
    }

    public boolean start(int qcarCamId, Surface surface) {
        if (surface == null || !isSupported()) return false;
        stop();
        this.nativeHandle = nativeStart(qcarCamId, surface);
        return this.nativeHandle != 0L;
    }

    public void setFps(int fps) {
        if (this.nativeHandle != 0L) {
            nativeSetFps(this.nativeHandle, fps);
        }
    }

    public void stop() {
        long h = this.nativeHandle;
        this.nativeHandle = 0L;
        if (h != 0L) {
            nativeStop(h);
        }
    }
}
