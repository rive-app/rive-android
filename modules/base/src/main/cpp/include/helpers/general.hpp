#pragma once

#include <android/log.h>
#include <jni.h>
#include <string>

#include "rive/factory.hpp"
#include "rive/file_asset_loader.hpp"

// Print only on debug builds.
#if defined(DEBUG) || defined(LOG)
// CMake builds print out a lot of gibberish with this macro - comment it out
// for now. #define LOG_TAG (std::string(__FILE__ ":") +
// std::to_string(__LINE__)).c_str()
#define LOG_TAG "rive-android-jni"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define EGL_ERR_CHECK() _check_egl_error(__FILE__, __LINE__)
#else
#define LOGE(...)
#define LOGW(...)
#define LOGD(...)
#define LOGI(...)
#define EGL_ERR_CHECK()
#endif

namespace rive_android
{
enum class RendererType
{
  None = -1,
  Rive = 0,
  Canvas = 1
};

extern JavaVM* g_JVM;
extern long g_sdkVersion;
void SetSDKVersion();
void LogReferenceTables();
// ffiGrants is a Rive Runtime Extension grant set id
// (rive_ffi_create_grant_set); 0 grants no extensions. It must outlive the
// imported file.
jlong Import(
    uint8_t*,
    jint,
    RendererType = RendererType::Rive,
    rive::FileAssetLoader* = nullptr,
    uint32_t ffiGrants = 0);

rive::Fit GetFit(uint8_t ordinal);
rive::Fit GetFit(JNIEnv*, jobject);
rive::Alignment GetAlignment(uint8_t ordinal);
rive::Alignment GetAlignment(JNIEnv*, jobject);
// Returns the renderer that draws content requested for `RendererType`: Canvas
// when the Rive renderer is requested but not supported on this device.
RendererType ResolveRendererType(RendererType);
rive::Factory* GetFactory(RendererType);
JNIEnv* GetJNIEnv();

void DetachThread();

#if defined(DEBUG) || defined(LOG)
// luigi: this redirects stderr to android log (probably want to ifdef this
// out for release)
[[noreturn]] void LogThread();
void _check_egl_error(const char*, int);
#endif
} // namespace rive_android
