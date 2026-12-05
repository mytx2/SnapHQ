#include <jni.h>
#include <android/native_window_jni.h>
#include <android/log.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <atomic>

#define LOG_TAG "SnapHD_NDK"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static std::atomic<long long> gFrameIndex(0);
static std::atomic<long long> gFrameDurationNs(16666666LL);

extern "C" JNIEXPORT void JNICALL
Java_com_example_snaphq_video_NativeBridge_initNativeWindow(
        JNIEnv* env, jobject /* this */, jobject jsurface, jint width, jint height, jint fps) {

    ANativeWindow* window = ANativeWindow_fromSurface(env, jsurface);
    if (!window) {
        LOGE("Failed to get ANativeWindow from Surface");
        return;
    }

    ANativeWindow_setBuffersGeometry(window, width, height, WINDOW_FORMAT_RGBA_8888);
    ANativeWindow_setFrameRate(window, fps, 0);

    gFrameDurationNs.store(1000000000LL / fps);
    gFrameIndex.store(0);

    LOGI("Native Window Initialized: %dx%d @ %d fps", width, height, fps);
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_example_snaphq_video_NativeBridge_getNextCfrPts(JNIEnv* env, jobject /* this */) {
    long long currentFrame = gFrameIndex.fetch_add(1);
    return currentFrame * gFrameDurationNs.load();
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_snaphq_video_NativeBridge_swapBuffersWithPts(
        JNIEnv* env, jobject /* this */, jlong eglDisplay, jlong eglSurface, jlong ptsNs) {

    PFNEGLPRESENTATIONTIMEANDROIDPROC eglPresentationTimeANDROID = 
        (PFNEGLPRESENTATIONTIMEANDROIDPROC) eglGetProcAddress("eglPresentationTimeANDROID");

    if (eglPresentationTimeANDROID) {
        eglPresentationTimeANDROID((EGLDisplay)eglDisplay, (EGLSurface)eglSurface, ptsNs);
    }

    eglSwapBuffers((EGLDisplay)eglDisplay, (EGLSurface)eglSurface);
}

extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void* reserved) {
    return JNI_VERSION_1_6;
}
