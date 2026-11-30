#include <android/log.h>
#include <jni.h>
#include <stdint.h>
#include <string.h>

#define TAG "RAHookNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

JNIEXPORT jint JNICALL
Java_com_ra_hook_Native_ping(JNIEnv *env, jclass clazz) {
    LOGI("NATIVE PING ok, built %s %s", __DATE__, __TIME__);
    return 42;
}