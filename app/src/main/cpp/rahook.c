#include <android/log.h>
#include <jni.h>
#include <stdint.h>
#include <string.h>
#include <unistd.h>
#include <dlfcn.h>
#include <stdio.h>

#define TAG "RAHookNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

/* ---- ShadowHook 动态解析 ---- */
typedef struct shadowhook_stub shadowhook_stub_t;
static int (*sh_init)(int, int);
static shadowhook_stub_t *(*sh_hook_sym_name)(const char *, const char *, void *, void **);
static int (*sh_errno)(void);
static const char *(*sh_msg)(int);
static int sh_tried = 0, sh_ok = 0, sh_init_rc = -1;

static int sh_boot(void) {
    if (sh_ok) return 1;
    if (sh_tried) return 0;
    sh_tried = 1;
    void *h = dlopen("libshadowhook.so", RTLD_NOW);
    if (!h) {
        LOGI("SH dlopen fail: %s", dlerror());
        return 0;
    }
    sh_init = (int (*)(int, int)) dlsym(h, "shadowhook_init");
    sh_hook_sym_name = (shadowhook_stub_t *(*)(const char *, const char *, void *, void **))
            dlsym(h, "shadowhook_hook_sym_name");
    sh_errno = (int (*)(void)) dlsym(h, "shadowhook_get_errno");
    sh_msg = (const char *(*)(int)) dlsym(h, "shadowhook_to_errmsg");
    if (!sh_init || !sh_hook_sym_name) {
        LOGI("SH dlsym fail init=%p hook=%p", (void *) sh_init, (void *) sh_hook_sym_name);
        return 0;
    }
    int rc = sh_init(0, 0);
    LOGI("SH init rc=%d msg=%s", rc, (sh_msg && rc) ? sh_msg(rc) : "ok");
    sh_init_rc = rc;
    sh_ok = 1;  /* 初始化报错也继续尝试 hook（可能只影响 linker 监控） */
    return 1;
}

/* ---- AAudio 录音读取 ---- */
typedef int32_t (*aaudio_read_t)(void *stream, void *buffer, int32_t numFrames,
                                 int64_t timeoutNanoseconds);
static aaudio_read_t orig_aaudio_read = NULL;
static volatile int rd_calls = 0;
static volatile int rd_frames = 0;

static int32_t proxy_aaudio_read(void *stream, void *buffer, int32_t numFrames,
                                 int64_t timeoutNanoseconds) {
    if (!orig_aaudio_read) return 0;
    int32_t n = orig_aaudio_read(stream, buffer, numFrames, timeoutNanoseconds);
    if (n > 0) {
        rd_frames += n;
        int c = __sync_add_and_fetch(&rd_calls, 1);
        if (c <= 8 || (c % 200) == 0) {
            unsigned short *p = (unsigned short *) buffer;
            LOGI("RD#%d frames=%d bytes=%d tot=%d s0=%d s1=%d", c, n, n * 4, rd_frames,
                 p ? p[0] : -1, p ? p[1] : -1);
        }
    }
    return n;
}

/* ---- AudioRecord::read 兜底 ---- */
typedef ssize_t (*arec_read_t)(void *thiz, void *buffer, size_t size);
static arec_read_t orig_arec_read = NULL;

static ssize_t proxy_arec_read(void *thiz, void *buffer, size_t size) {
    if (!orig_arec_read) return -1;
    ssize_t n = orig_arec_read(thiz, buffer, size);
    if (n > 0) {
        int c = __sync_add_and_fetch(&rd_calls, 1);
        if (c % 200 == 0) LOGI("AREC#%d bytes=%d", c, (int) n);
    }
    return n;
}

static char status[512];

JNIEXPORT jstring JNICALL
Java_com_ra_hook_Native_hooks(JNIEnv *env, jclass clazz) {
    status[0] = 0;
    if (!sh_boot()) {
        return (*env)->NewStringUTF(env, "SH unavailable");
    }
    if (!orig_aaudio_read) {
        void *h = dlopen("libaaudio.so", RTLD_NOW);
        LOGI("HOOKS dlopen aa=%p %s", h, h ? "ok" : dlerror());
        void *orig = NULL;
        shadowhook_stub_t *s = sh_hook_sym_name("libaaudio.so", "AAudioStream_read",
                                                (void *) proxy_aaudio_read, &orig);
        if (s) {
            orig_aaudio_read = (aaudio_read_t) orig;
            strncat(status, "AAudio_read=OK ", sizeof(status) - strlen(status) - 1);
        } else {
            strncat(status, "AAudio_read=miss ", sizeof(status) - strlen(status) - 1);
            LOGI("HOOKS aa miss errno=%d msg=%s", sh_errno ? sh_errno() : -1,
                 (sh_errno && sh_msg) ? sh_msg(sh_errno()) : "?");
        }
    } else {
        strncat(status, "AAudio_read=dup ", sizeof(status) - strlen(status) - 1);
    }
    if (!orig_arec_read) {
        void *orig = NULL;
        shadowhook_stub_t *s = sh_hook_sym_name("libaudioclient.so",
                                                "_ZN7android11AudioRecord4readEPvm",
                                                (void *) proxy_arec_read, &orig);
        if (!s) {
            s = sh_hook_sym_name("libaudioclient.so",
                                 "_ZN7android11AudioRecord4readEPvj",
                                 (void *) proxy_arec_read, &orig);
        }
        if (s) {
            orig_arec_read = (arec_read_t) orig;
            strncat(status, "ARec_read=OK", sizeof(status) - strlen(status) - 1);
        } else {
            strncat(status, "ARec_read=miss", sizeof(status) - strlen(status) - 1);
        }
    } else {
        strncat(status, "ARec_read=dup", sizeof(status) - strlen(status) - 1);
    }
    LOGI("HOOKS %s", status);
    return (*env)->NewStringUTF(env, status);
}

JNIEXPORT jstring JNICALL
Java_com_ra_hook_Native_stats(JNIEnv *env, jclass clazz) {
    char b[128];
    snprintf(b, sizeof(b), "calls=%d frames=%d", rd_calls, rd_frames);
    return (*env)->NewStringUTF(env, b);
}

JNIEXPORT jint JNICALL
Java_com_ra_hook_Native_ping(JNIEnv *env, jclass clazz) {
    LOGI("NATIVE PING ok, built %s %s", __DATE__, __TIME__);
    return 42;
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    LOGI("JNI_OnLoad rahook pid=%d", getpid());
    sh_boot();
    return JNI_VERSION_1_6;
}