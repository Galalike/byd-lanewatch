#include <jni.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <dlfcn.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <atomic>

#define TAG "QCarCamLW"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

constexpr const char* kAisClientPath = "/vendor/lib64/libais_client.so";
constexpr uint32_t kQCarCamColorFmtUyvy8 = 0x07080102u;
constexpr uint32_t kDefaultWidth = 1920;
constexpr uint32_t kDefaultHeight = 1300;
constexpr uint32_t kCropHeight = 1080;
constexpr int kBufferCount = 4;

typedef int32_t qcarcam_ret_t;
typedef void* qcarcam_hndl_t;

typedef struct {
    uint32_t version;
    uint32_t flags;
} qcarcam_init_t;

typedef struct {
    uint32_t width;
    uint32_t height;
    uint32_t stride;
    uint32_t size;
    void* p_buf;
} qcarcam_plane_t;

typedef struct {
    qcarcam_plane_t planes[3];
    uint32_t n_planes;
    uint32_t reserved;
} qcarcam_buffer_t;

typedef struct {
    uint32_t color_fmt;
    uint32_t reserved;
    qcarcam_buffer_t* buffers;
    uint32_t n_buffers;
    uint32_t flags;
} qcarcam_buffers_t;

typedef struct {
    uint32_t idx;
    uint32_t flags;
    uint64_t seq_no;
    uint64_t timestamp;
    uint64_t sof_timestamp;
    uint32_t field_type;
    uint32_t reserved;
} qcarcam_frame_info_t;

typedef qcarcam_ret_t (*qcarcam_initialize_fn)(const qcarcam_init_t*);
typedef qcarcam_ret_t (*qcarcam_uninitialize_fn)(void);
typedef qcarcam_hndl_t (*qcarcam_open_fn)(uint32_t input_id);
typedef qcarcam_ret_t (*qcarcam_close_fn)(qcarcam_hndl_t);
typedef qcarcam_ret_t (*qcarcam_s_buffers_fn)(qcarcam_hndl_t, const qcarcam_buffers_t*);
typedef qcarcam_ret_t (*qcarcam_start_fn)(qcarcam_hndl_t);
typedef qcarcam_ret_t (*qcarcam_stop_fn)(qcarcam_hndl_t);
typedef qcarcam_ret_t (*qcarcam_get_frame_fn)(qcarcam_hndl_t, qcarcam_frame_info_t*, uint64_t timeout_ns, uint32_t flags);
typedef qcarcam_ret_t (*qcarcam_release_frame_fn)(qcarcam_hndl_t, uint32_t idx);

struct AisApi {
    void* lib = nullptr;
    qcarcam_initialize_fn initialize = nullptr;
    qcarcam_uninitialize_fn uninitialize = nullptr;
    qcarcam_open_fn open = nullptr;
    qcarcam_close_fn close = nullptr;
    qcarcam_s_buffers_fn s_buffers = nullptr;
    qcarcam_start_fn start = nullptr;
    qcarcam_stop_fn stop = nullptr;
    qcarcam_get_frame_fn get_frame = nullptr;
    qcarcam_release_frame_fn release_frame = nullptr;
    bool initialized = false;
};

static pthread_mutex_t g_ais_lock = PTHREAD_MUTEX_INITIALIZER;
static AisApi g_ais;

bool ensureAisLoaded() {
    pthread_mutex_lock(&g_ais_lock);
    if (g_ais.lib != nullptr && g_ais.initialized) {
        pthread_mutex_unlock(&g_ais_lock);
        return true;
    }
    if (g_ais.lib == nullptr) {
        g_ais.lib = dlopen(kAisClientPath, RTLD_NOW);
        if (!g_ais.lib) {
            LOGE("dlopen(%s) failed: %s", kAisClientPath, dlerror());
            pthread_mutex_unlock(&g_ais_lock);
            return false;
        }
        g_ais.initialize = reinterpret_cast<qcarcam_initialize_fn>(dlsym(g_ais.lib, "qcarcam_initialize"));
        g_ais.uninitialize = reinterpret_cast<qcarcam_uninitialize_fn>(dlsym(g_ais.lib, "qcarcam_uninitialize"));
        g_ais.open = reinterpret_cast<qcarcam_open_fn>(dlsym(g_ais.lib, "qcarcam_open"));
        g_ais.close = reinterpret_cast<qcarcam_close_fn>(dlsym(g_ais.lib, "qcarcam_close"));
        g_ais.s_buffers = reinterpret_cast<qcarcam_s_buffers_fn>(dlsym(g_ais.lib, "qcarcam_s_buffers"));
        g_ais.start = reinterpret_cast<qcarcam_start_fn>(dlsym(g_ais.lib, "qcarcam_start"));
        g_ais.stop = reinterpret_cast<qcarcam_stop_fn>(dlsym(g_ais.lib, "qcarcam_stop"));
        g_ais.get_frame = reinterpret_cast<qcarcam_get_frame_fn>(dlsym(g_ais.lib, "qcarcam_get_frame"));
        g_ais.release_frame = reinterpret_cast<qcarcam_release_frame_fn>(dlsym(g_ais.lib, "qcarcam_release_frame"));
    }
    if (!g_ais.initialize || !g_ais.open || !g_ais.close || !g_ais.s_buffers
            || !g_ais.start || !g_ais.stop || !g_ais.get_frame || !g_ais.release_frame) {
        LOGE("Missing required qcarcam symbols in libais_client.so");
        pthread_mutex_unlock(&g_ais_lock);
        return false;
    }
    if (!g_ais.initialized) {
        qcarcam_init_t init_params{};
        init_params.version = 0x0200;
        init_params.flags = 0;
        int32_t rc = g_ais.initialize(&init_params);
        if (rc != 0) {
            LOGW("qcarcam_initialize(0x0200) returned %d, retrying nullptr", rc);
            rc = g_ais.initialize(nullptr);
        }
        if (rc != 0) {
            LOGE("qcarcam_initialize failed rc=%d", rc);
            pthread_mutex_unlock(&g_ais_lock);
            return false;
        }
        g_ais.initialized = true;
        LOGI("qcarcam_initialize OK");
    }
    pthread_mutex_unlock(&g_ais_lock);
    return true;
}

static inline uint8_t clampByte(int v) {
    return static_cast<uint8_t>(v < 0 ? 0 : (v > 255 ? 255 : v));
}

void uyvyToRgba8888(const uint8_t* src, uint32_t srcStride,
                    uint8_t* dst, int32_t dstStridePixels,
                    uint32_t width, uint32_t srcHeight, uint32_t outHeight) {
    uint32_t cropTop = (srcHeight > outHeight) ? (srcHeight - outHeight) / 2 : 0;
    for (uint32_t y = 0; y < outHeight; ++y) {
        const uint8_t* s = src + (cropTop + y) * srcStride;
        uint8_t* d = dst + y * static_cast<uint32_t>(dstStridePixels) * 4u;
        for (uint32_t x = 0; x < width; x += 2) {
            int u  = static_cast<int>(s[0]) - 128;
            int y0 = static_cast<int>(s[1]) - 16;
            int v  = static_cast<int>(s[2]) - 128;
            int y1 = static_cast<int>(s[3]) - 16;
            s += 4;

            int c0 = 298 * (y0 < 0 ? 0 : y0);
            int c1 = 298 * (y1 < 0 ? 0 : y1);
            int rAdd = 409 * v + 128;
            int gSub = -100 * u - 208 * v + 128;
            int bAdd = 516 * u + 128;

            d[0] = clampByte((c0 + rAdd) >> 8);
            d[1] = clampByte((c0 + gSub) >> 8);
            d[2] = clampByte((c0 + bAdd) >> 8);
            d[3] = 255;

            d[4] = clampByte((c1 + rAdd) >> 8);
            d[5] = clampByte((c1 + gSub) >> 8);
            d[6] = clampByte((c1 + bAdd) >> 8);
            d[7] = 255;
            d += 8;
        }
    }
}

struct QCarCamSession {
    int camId = 0;
    ANativeWindow* window = nullptr;
    qcarcam_hndl_t handle = nullptr;
    qcarcam_buffer_t buffers[kBufferCount]{};
    void* rawPtrs[kBufferCount]{};
    uint32_t width = kDefaultWidth;
    uint32_t height = kDefaultHeight;
    uint32_t stride = kDefaultWidth * 2;
    uint32_t outHeight = kCropHeight;
    std::atomic<bool> running{false};
    std::atomic<int> targetFps{25};
    pthread_t thread{};
    bool threadCreated = false;
};

void* captureThreadFunc(void* arg) {
    auto* sess = reinterpret_cast<QCarCamSession*>(arg);
    LOGI("Capture thread started camId=%d", sess->camId);
    while (sess->running.load()) {
        qcarcam_frame_info_t fi{};
        int32_t rc = g_ais.get_frame(sess->handle, &fi, 100000000ULL /* 100ms */, 0);
        if (rc != 0) {
            continue;
        }
        uint32_t idx = fi.idx;
        if (idx < kBufferCount && sess->rawPtrs[idx] && sess->window) {
            ANativeWindow_Buffer outBuf{};
            if (ANativeWindow_lock(sess->window, &outBuf, nullptr) == 0) {
                if (outBuf.bits != nullptr) {
                    uint32_t copyW = (static_cast<uint32_t>(outBuf.width) < sess->width)
                            ? static_cast<uint32_t>(outBuf.width) : sess->width;
                    uint32_t copyH = (static_cast<uint32_t>(outBuf.height) < sess->outHeight)
                            ? static_cast<uint32_t>(outBuf.height) : sess->outHeight;
                    uyvyToRgba8888(
                            reinterpret_cast<const uint8_t*>(sess->rawPtrs[idx]),
                            sess->stride,
                            reinterpret_cast<uint8_t*>(outBuf.bits),
                            outBuf.stride,
                            copyW,
                            sess->height,
                            copyH);
                }
                ANativeWindow_unlockAndPost(sess->window);
            }
        }
        g_ais.release_frame(sess->handle, idx);
        int fps = sess->targetFps.load();
        if (fps > 0 && fps <= 5) {
            usleep(static_cast<useconds_t>(1000000 / fps));
        }
    }
    LOGI("Capture thread exiting camId=%d", sess->camId);
    return nullptr;
}

void destroySession(QCarCamSession* sess) {
    if (!sess) return;
    sess->running.store(false);
    if (sess->threadCreated) {
        pthread_join(sess->thread, nullptr);
        sess->threadCreated = false;
    }
    if (sess->handle) {
        g_ais.stop(sess->handle);
        g_ais.close(sess->handle);
        sess->handle = nullptr;
    }
    for (int i = 0; i < kBufferCount; ++i) {
        if (sess->rawPtrs[i]) {
            free(sess->rawPtrs[i]);
            sess->rawPtrs[i] = nullptr;
        }
    }
    if (sess->window) {
        ANativeWindow_release(sess->window);
        sess->window = nullptr;
    }
    delete sess;
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_nineoad_bydsignpicinpic_camera_QCarCamFeed_nativeIsSupported(JNIEnv*, jclass) {
    return access(kAisClientPath, F_OK) == 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_com_nineoad_bydsignpicinpic_camera_QCarCamFeed_nativeStart(
        JNIEnv* env, jclass, jint camId, jobject surface) {
    if (!surface || !ensureAisLoaded()) {
        return 0;
    }
    ANativeWindow* win = ANativeWindow_fromSurface(env, surface);
    if (!win) {
        LOGE("ANativeWindow_fromSurface failed");
        return 0;
    }
    ANativeWindow_setBuffersGeometry(win, kDefaultWidth, kCropHeight, WINDOW_FORMAT_RGBA_8888);

    auto* sess = new QCarCamSession();
    sess->camId = camId;
    sess->window = win;

    sess->handle = g_ais.open(static_cast<uint32_t>(camId));
    if (!sess->handle) {
        LOGE("qcarcam_open(%d) failed", camId);
        destroySession(sess);
        return 0;
    }

    uint32_t planeSize = sess->stride * sess->height;
    for (int i = 0; i < kBufferCount; ++i) {
        void* ptr = nullptr;
        if (posix_memalign(&ptr, 4096, planeSize) != 0 || !ptr) {
            LOGE("posix_memalign failed for buffer %d", i);
            destroySession(sess);
            return 0;
        }
        memset(ptr, 0, planeSize);
        sess->rawPtrs[i] = ptr;
        sess->buffers[i].n_planes = 1;
        sess->buffers[i].planes[0].width = sess->width;
        sess->buffers[i].planes[0].height = sess->height;
        sess->buffers[i].planes[0].stride = sess->stride;
        sess->buffers[i].planes[0].size = planeSize;
        sess->buffers[i].planes[0].p_buf = ptr;
    }

    qcarcam_buffers_t bufDesc{};
    bufDesc.color_fmt = kQCarCamColorFmtUyvy8;
    bufDesc.buffers = sess->buffers;
    bufDesc.n_buffers = kBufferCount;
    bufDesc.flags = 0;

    int32_t rc = g_ais.s_buffers(sess->handle, &bufDesc);
    if (rc != 0) {
        LOGE("qcarcam_s_buffers(%d) failed rc=%d", camId, rc);
        destroySession(sess);
        return 0;
    }

    rc = g_ais.start(sess->handle);
    if (rc != 0) {
        LOGE("qcarcam_start(%d) failed rc=%d", camId, rc);
        destroySession(sess);
        return 0;
    }

    sess->running.store(true);
    if (pthread_create(&sess->thread, nullptr, captureThreadFunc, sess) != 0) {
        LOGE("pthread_create failed");
        destroySession(sess);
        return 0;
    }
    sess->threadCreated = true;
    LOGI("QCarCam started camId=%d (%ux%u -> %ux%u)", camId, sess->width, sess->height, sess->width, sess->outHeight);
    return reinterpret_cast<jlong>(sess);
}

JNIEXPORT void JNICALL
Java_com_nineoad_bydsignpicinpic_camera_QCarCamFeed_nativeSetFps(
        JNIEnv*, jclass, jlong handle, jint fps) {
    auto* sess = reinterpret_cast<QCarCamSession*>(handle);
    if (sess) {
        sess->targetFps.store(fps);
    }
}

JNIEXPORT void JNICALL
Java_com_nineoad_bydsignpicinpic_camera_QCarCamFeed_nativeStop(
        JNIEnv*, jclass, jlong handle) {
    auto* sess = reinterpret_cast<QCarCamSession*>(handle);
    destroySession(sess);
}

} // extern "C"
