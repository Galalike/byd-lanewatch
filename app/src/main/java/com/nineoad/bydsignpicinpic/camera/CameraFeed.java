package com.nineoad.bydsignpicinpic.camera;

import android.hardware.JNIBMMCamera;
import android.util.Log;
import android.view.Surface;

/* JADX INFO: loaded from: classes.dex */
public class CameraFeed {
    private static final String TAG = "CameraFeed";
    private JNIBMMCamera cam;
    private Object avmCamObj;
    private final java.util.Map<Integer, QCarCamFeed> qcarStreams = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile boolean diLink5Mode = false;
    private volatile boolean running;
    private volatile int currentFps = 25;
    private volatile int previewWidth = 1920;
    private volatile int previewHeight = 1080;
    private volatile int currentCamId = 1;
    private volatile int activeSurfaceMode = 0;

    public int getPreviewWidth() {
        return this.previewWidth;
    }

    public int getPreviewHeight() {
        return this.previewHeight;
    }

    public int getCurrentCamId() {
        return this.currentCamId;
    }

    public int getActiveSurfaceMode() {
        return this.activeSurfaceMode;
    }

    public void setFps(int fps) {
        if (!this.running || this.currentFps == fps) {
            return;
        }
        if (this.diLink5Mode) {
            for (QCarCamFeed qf : this.qcarStreams.values()) {
                qf.setFps(fps);
            }
            this.currentFps = fps;
            return;
        }
        if (this.avmCamObj != null) {
            try {
                this.avmCamObj.getClass().getMethod("setCameraFPS", int.class).invoke(this.avmCamObj, fps);
                this.currentFps = fps;
                Log.i(TAG, "avmCam setCameraFPS=" + fps);
            } catch (Throwable th) {
                Log.w(TAG, "avmCam setCameraFPS(" + fps + ") failed: " + th);
            }
            return;
        }
        JNIBMMCamera jNIBMMCamera = this.cam;
        if (jNIBMMCamera == null) {
            return;
        }
        try {
            jNIBMMCamera.nativeSetCameraFPS(fps);
            this.currentFps = fps;
            Log.i(TAG, "setCameraFPS=" + fps);
        } catch (Throwable th) {
            Log.w(TAG, "setCameraFPS(" + fps + ") failed: " + th);
        }
    }

    public boolean start(Surface surface, int i, int i2) {
        if (QCarCamFeed.isSupported()) {
            this.diLink5Mode = true;
            this.currentCamId = i;
            this.previewWidth = 1920;
            this.previewHeight = 1080;
            this.running = true;
            Log.i(TAG, "CameraFeed started in DiLink 5.0 QCarCam mode");
            return true;
        }
        try {
            this.currentCamId = i;
            JNIBMMCamera jNIBMMCamera = new JNIBMMCamera(i);
            this.cam = jNIBMMCamera;
            try {
                if (!jNIBMMCamera.nativeOpen(i)) {
                    Log.w(TAG, "nativeOpen(" + i + ") = false; trying AVMCamera(id, 0) fallback");
                    safeClose();
                    return startViaAvmCameraInstance(surface, i, i2);
                }
                int iNativeGetPreviewWidth = this.cam.nativeGetPreviewWidth();
                int iNativeGetPreviewHeight = this.cam.nativeGetPreviewHeight();
                if (iNativeGetPreviewWidth <= 0 || iNativeGetPreviewHeight <= 0) {
                    iNativeGetPreviewWidth = 1920;
                    iNativeGetPreviewHeight = 1080;
                }
                this.previewWidth = iNativeGetPreviewWidth;
                this.previewHeight = iNativeGetPreviewHeight;
                this.cam.nativeSetPreviewSize(iNativeGetPreviewWidth, iNativeGetPreviewHeight);
                this.cam.nativeSetCameraFPS(25);
                boolean surfaceAdded = false;
                for (int mode = 0; mode <= 3; mode++) {
                    try {
                        boolean ok = this.cam.nativeAddPreviewSurface(surface, mode);
                        Log.i(TAG, "cam " + i + " addPreviewSurface mode=" + mode + " ok=" + ok + " (" + iNativeGetPreviewWidth + "x" + iNativeGetPreviewHeight + ")");
                        if (ok) {
                            this.activeSurfaceMode = mode;
                            surfaceAdded = true;
                            break;
                        }
                    } catch (Throwable thMode) {
                        Log.w(TAG, "cam " + i + " addPreviewSurface mode=" + mode + " threw: " + thMode);
                    }
                }
                if (!surfaceAdded) {
                    Log.w(TAG, "cam " + i + " nativeAddPreviewSurface failed for all modes 0..3; trying AVMCamera fallback");
                    safeClose();
                    return startViaAvmCameraInstance(surface, i, i2);
                }
                try {
                    this.cam.nativeSetDisplayOrientation(surface, i2);
                } catch (Throwable unused) {
                }
                this.running = this.cam.nativeStartPreview();
                Log.i(TAG, "cam " + i + " startPreview=" + this.running);
                if (!this.running) {
                    safeClose();
                    return startViaAvmCameraInstance(surface, i, i2);
                }
                return this.running;
            } catch (Throwable th) {
                Log.e(TAG, "start failed: " + th + "; trying AVMCamera fallback");
                safeClose();
                return startViaAvmCameraInstance(surface, i, i2);
            }
        } catch (Throwable th2) {
            Log.e(TAG, "load/construct failed: " + th2 + "; trying AVMCamera fallback");
            return startViaAvmCameraInstance(surface, i, i2);
        }
    }

    private static Class<?> loadAvmCameraClass() {
        try {
            return Class.forName("android.hardware.AVMCamera");
        } catch (Throwable ignored) {
        }
        String[] jarPaths = {"/system/framework/dilink-framework.jar", "/system/framework/bmmcamera.jar"};
        ClassLoader cl = CameraFeed.class.getClassLoader();
        if (cl != null) {
            for (String jar : jarPaths) {
                try {
                    cl.getClass().getMethod("addDexPath", String.class).invoke(cl, jar);
                } catch (Throwable ignored) {
                }
            }
        }
        try {
            return Class.forName("android.hardware.AVMCamera");
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object openAvmCameraInstance(int camId) throws Exception {
        Class<?> cls = loadAvmCameraClass();
        if (cls == null) return null;
        java.lang.reflect.Constructor<?> ctor = cls.getConstructor(int.class, int.class);
        Object obj = ctor.newInstance(camId, 0);
        try {
            Object res = cls.getMethod("open").invoke(obj);
            if (res instanceof Boolean && !((Boolean) res)) {
                try { cls.getMethod("close").invoke(obj); } catch (Throwable ignored) {}
                return null;
            }
        } catch (NoSuchMethodException e) {
            Object res = cls.getMethod("open", int.class).invoke(obj, camId);
            if (res instanceof Boolean && !((Boolean) res)) {
                try { cls.getMethod("close").invoke(obj); } catch (Throwable ignored) {}
                return null;
            }
        }
        return obj;
    }

    public static int[] probeAvmCameraInstanceSize(int camId) {
        Object obj = null;
        try {
            obj = openAvmCameraInstance(camId);
            if (obj == null) return null;
            int w = (Integer) obj.getClass().getMethod("getPreviewWidth").invoke(obj);
            int h = (Integer) obj.getClass().getMethod("getPreviewHeight").invoke(obj);
            return new int[]{w, h};
        } catch (Throwable t) {
            return null;
        } finally {
            if (obj != null) {
                try { obj.getClass().getMethod("close").invoke(obj); } catch (Throwable ignored) {}
            }
        }
    }

    private boolean startViaAvmCameraInstance(Surface surface, int camId, int orient) {
        try {
            Object obj = openAvmCameraInstance(camId);
            if (obj == null) {
                Log.w(TAG, "AVMCamera(" + camId + ", 0).open() failed");
                return false;
            }
            this.avmCamObj = obj;
            this.currentCamId = camId;
            Class<?> cls = obj.getClass();
            int w = 5120;
            int h = 960;
            try {
                int pw = (Integer) cls.getMethod("getPreviewWidth").invoke(obj);
                int ph = (Integer) cls.getMethod("getPreviewHeight").invoke(obj);
                if (pw > 0 && ph > 0) {
                    w = pw;
                    h = ph;
                }
            } catch (Throwable ignored) {
            }
            this.previewWidth = w;
            this.previewHeight = h;
            try { cls.getMethod("setPreviewSize", int.class, int.class).invoke(obj, w, h); } catch (Throwable ignored) {}
            try { cls.getMethod("setCameraFPS", int.class).invoke(obj, 25); } catch (Throwable ignored) {}

            boolean surfaceAdded = false;
            java.lang.reflect.Method addSurf = cls.getMethod("addPreviewSurface", Surface.class, int.class);
            for (int mode = 0; mode <= 3; mode++) {
                try {
                    Object okObj = addSurf.invoke(obj, surface, mode);
                    boolean ok = !(okObj instanceof Boolean) || (Boolean) okObj;
                    Log.i(TAG, "AVMCamera(" + camId + ") addPreviewSurface mode=" + mode + " ok=" + ok + " (" + w + "x" + h + ")");
                    if (ok) {
                        this.activeSurfaceMode = mode;
                        surfaceAdded = true;
                        break;
                    }
                } catch (Throwable thMode) {
                    Log.w(TAG, "AVMCamera(" + camId + ") addPreviewSurface mode=" + mode + " threw: " + thMode);
                }
            }
            if (!surfaceAdded) {
                safeClose();
                return false;
            }
            try { cls.getMethod("setDisplayOrientation", Surface.class, int.class).invoke(obj, surface, orient); } catch (Throwable ignored) {}
            Object startRes = cls.getMethod("startPreview").invoke(obj);
            this.running = !(startRes instanceof Boolean) || (Boolean) startRes;
            Log.i(TAG, "AVMCamera(" + camId + ") startPreview=" + this.running);
            if (!this.running) {
                safeClose();
            }
            return this.running;
        } catch (Throwable t) {
            Log.e(TAG, "startViaAvmCameraInstance(" + camId + ") failed: " + t);
            safeClose();
            return false;
        }
    }

    public boolean addSurface(Surface surface, int i) {
        if (this.diLink5Mode) {
            if (surface == null || i < 0) return false;
            QCarCamFeed existing = this.qcarStreams.get(i);
            if (existing != null) {
                return true;
            }
            int qcarId = QCarCamFeed.mapSlotToQCarCamId(i);
            QCarCamFeed qf = new QCarCamFeed();
            boolean ok = qf.start(qcarId, surface);
            if (ok) {
                qf.setFps(this.currentFps);
                this.qcarStreams.put(i, qf);
            }
            Log.i(TAG, "DiLink 5 addSurface slot=" + i + " -> qcarCamId=" + qcarId + " ok=" + ok);
            return ok;
        }
        if (this.avmCamObj != null) {
            try {
                Object okObj = this.avmCamObj.getClass().getMethod("addPreviewSurface", Surface.class, int.class).invoke(this.avmCamObj, surface, i);
                boolean ok = !(okObj instanceof Boolean) || (Boolean) okObj;
                try { this.avmCamObj.getClass().getMethod("setDisplayOrientation", Surface.class, int.class).invoke(this.avmCamObj, surface, 0); } catch (Throwable ignored) {}
                Log.i(TAG, "avmCam addSurface idx=" + i + " ok=" + ok);
                return ok;
            } catch (Throwable th) {
                Log.e(TAG, "avmCam addSurface(" + i + ") failed: " + th);
                return false;
            }
        }
        JNIBMMCamera jNIBMMCamera = this.cam;
        if (jNIBMMCamera == null) {
            return false;
        }
        try {
            boolean zNativeAddPreviewSurface = jNIBMMCamera.nativeAddPreviewSurface(surface, i);
            try {
                this.cam.nativeSetDisplayOrientation(surface, 0);
            } catch (Throwable unused) {
            }
            Log.i(TAG, "addSurface idx=" + i + " ok=" + zNativeAddPreviewSurface);
            return zNativeAddPreviewSurface;
        } catch (Throwable th) {
            Log.e(TAG, "addSurface(" + i + ") failed: " + th);
            return false;
        }
    }

    public void rmSurface(Surface surface, int i) {
        if (this.diLink5Mode) {
            QCarCamFeed qf = this.qcarStreams.remove(i);
            if (qf != null) {
                qf.stop();
            }
            return;
        }
        if (this.avmCamObj != null) {
            try {
                this.avmCamObj.getClass().getMethod("rmPreviewSurface", Surface.class, int.class).invoke(this.avmCamObj, surface, i);
            } catch (Throwable ignored) {}
            return;
        }
        JNIBMMCamera jNIBMMCamera = this.cam;
        if (jNIBMMCamera == null) {
            return;
        }
        try {
            jNIBMMCamera.nativeRmPreviewSurface(surface, i);
        } catch (Throwable unused) {
        }
    }

    public boolean isRunning() {
        return this.running;
    }

    public void stop() {
        this.running = false;
        if (this.diLink5Mode) {
            for (QCarCamFeed qf : this.qcarStreams.values()) {
                qf.stop();
            }
            this.qcarStreams.clear();
            this.diLink5Mode = false;
            return;
        }
        if (this.avmCamObj != null) {
            try {
                this.avmCamObj.getClass().getMethod("stopPreview").invoke(this.avmCamObj);
            } catch (Throwable ignored) {}
            safeClose();
            return;
        }
        JNIBMMCamera jNIBMMCamera = this.cam;
        if (jNIBMMCamera != null) {
            try {
                jNIBMMCamera.nativeStopPreview();
            } catch (Throwable unused) {
            }
            safeClose();
        }
    }

    private void safeClose() {
        if (this.avmCamObj != null) {
            try {
                this.avmCamObj.getClass().getMethod("close").invoke(this.avmCamObj);
            } catch (Throwable ignored) {}
            this.avmCamObj = null;
        }
        JNIBMMCamera jNIBMMCamera = this.cam;
        if (jNIBMMCamera != null) {
            try {
                jNIBMMCamera.nativeClose();
            } catch (Throwable unused) {
            }
            this.cam = null;
        }
    }
}
