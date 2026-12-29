// JNI bindings for app.rive.runtime.kotlin.core.RiveRuntimeExtensions.
//
// Thin wrappers over the AnimaScript FFI C ABI (rive/wasm/ffi_abi.h). The
// rive_ffi_* symbols always exist in librive-android: builds without the
// AnimaScript (WASM) scripting VM link failing stubs
// (runtime/src/wasm/wasm_ffi_stub.cpp). Referencing them here unconditionally
// also pulls that archive member into the shared library so runtime extension
// libraries can link against the exported ABI (see rive-android.map.txt).

#include <cstdint>
#include <jni.h>
#include <string>
#include <vector>

#include "rive/wasm/ffi_abi.h"

extern "C"
{
  JNIEXPORT jboolean JNICALL
  Java_app_rive_runtime_kotlin_core_RiveRuntimeExtensions_cppIsAvailable(
      JNIEnv*,
      jobject)
  {
#ifdef WITH_RIVE_SCRIPTING_WASM
    return JNI_TRUE;
#else
    return JNI_FALSE;
#endif
  }

  // Returns the runtime's rive_ffi_status (RIVE_FFI_OK == 0). Builds without
  // the AnimaScript VM link the stub, which answers RIVE_FFI_ERR_UNAVAILABLE.
  JNIEXPORT jint JNICALL
  Java_app_rive_runtime_kotlin_core_RiveRuntimeExtensions_cppRegister(
      JNIEnv*,
      jobject,
      jlong descriptorPointer)
  {
    auto* desc = reinterpret_cast<const rive_ffi_extension_desc*>(
        static_cast<uintptr_t>(descriptorPointer));
    return static_cast<jint>(rive_ffi_register_extension(desc));
  }

  JNIEXPORT jstring JNICALL
  Java_app_rive_runtime_kotlin_core_RiveRuntimeExtensions_cppStatusMessage(
      JNIEnv* env,
      jobject,
      jint status)
  {
    return env->NewStringUTF(
        rive_ffi_status_message(static_cast<rive_ffi_status>(status)));
  }

  JNIEXPORT jint JNICALL
  Java_app_rive_runtime_kotlin_core_RiveRuntimeExtensions_cppCreateGrantSet(
      JNIEnv* env,
      jobject,
      jobjectArray jNames)
  {
    jsize count = jNames == nullptr ? 0 : env->GetArrayLength(jNames);
    std::vector<std::string> storage;
    storage.reserve(static_cast<size_t>(count));
    for (jsize i = 0; i < count; ++i)
    {
      auto jStr = static_cast<jstring>(env->GetObjectArrayElement(jNames, i));
      if (jStr == nullptr)
      {
        continue;
      }
      const char* chars = env->GetStringUTFChars(jStr, nullptr);
      if (chars != nullptr)
      {
        storage.emplace_back(chars);
        env->ReleaseStringUTFChars(jStr, chars);
      }
      env->DeleteLocalRef(jStr);
    }
    std::vector<rive_ffi_grant> grants;
    grants.reserve(storage.size());
    for (const auto& name : storage)
    {
      grants.push_back(rive_ffi_grant{name.c_str(), nullptr});
    }
    return static_cast<jint>(rive_ffi_create_grant_set(
        grants.empty() ? nullptr : grants.data(),
        static_cast<uint32_t>(grants.size())));
  }

  JNIEXPORT void JNICALL
  Java_app_rive_runtime_kotlin_core_RiveRuntimeExtensions_cppDestroyGrantSet(
      JNIEnv*,
      jobject,
      jint grantSetId)
  {
    rive_ffi_release_grant_set(static_cast<uint32_t>(grantSetId));
  }
}
