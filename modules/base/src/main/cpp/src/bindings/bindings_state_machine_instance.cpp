#include <jni.h>
#include <string>

#include "helpers/conversions.hpp"
#include "helpers/jni_string.hpp"
#include "jni_refs.hpp"
#include "rive/animation/state_machine.hpp"
#include "rive/animation/state_machine_instance.hpp"
#include "rive/event_report.hpp"
#include "rive/hit_result.hpp"
#include "rive/math/vec2d.hpp"
#include "rive/viewmodel/runtime/viewmodel_instance_runtime.hpp"
#include "rive/viewmodel/viewmodel_instance.hpp"

#ifdef __cplusplus
extern "C"
{
#endif
  using namespace rive_android;

  JNIEXPORT jboolean JNICALL
  Java_app_rive_runtime_kotlin_core_StateMachineInstance_cppAdvance(
      JNIEnv*,
      jobject,
      jlong ref,
      jfloat elapsedTime)
  {
    auto stateMachineInstance = reinterpret_cast<rive::StateMachineInstance*>(
        ref);
    return stateMachineInstance->advanceAndApply(elapsedTime);
  }

  JNIEXPORT jint JNICALL
  Java_app_rive_runtime_kotlin_core_StateMachineInstance_cppStateChangedCount(
      JNIEnv*,
      jobject,
      jlong ref)
  {
    auto stateMachineInstance = reinterpret_cast<rive::StateMachineInstance*>(
        ref);
    return SizeTToInt(stateMachineInstance->stateChangedCount());
  }

  JNIEXPORT jlong JNICALL
  Java_app_rive_runtime_kotlin_core_StateMachineInstance_cppStateChangedByIndex(
      JNIEnv*,
      jobject,
      jlong ref,
      jint index)
  {
    auto stateMachineInstance = reinterpret_cast<rive::StateMachineInstance*>(
        ref);
    return (jlong)stateMachineInstance->stateChangedByIndex(index);
  }

  JNIEXPORT jint JNICALL
  Java_app_rive_runtime_kotlin_core_StateMachineInstance_cppReportedEventCount(
      JNIEnv*,
      jobject,
      jlong ref)
  {
    auto stateMachineInstance = reinterpret_cast<rive::StateMachineInstance*>(
        ref);
    return SizeTToInt(stateMachineInstance->reportedEventCount());
  }

  JNIEXPORT jobject JNICALL
  Java_app_rive_runtime_kotlin_core_StateMachineInstance_cppReportedEventAt(
      JNIEnv* env,
      jobject,
      jlong ref,
      jint index)
  {
    auto stateMachineInstance = reinterpret_cast<rive::StateMachineInstance*>(
        ref);
    const rive::EventReport eventReport = stateMachineInstance->reportedEventAt(
        index);

    return env->NewObject(
        GetRiveEventReportClass(),
        GetRiveEventReportConstructorId(),
        (jlong)eventReport.event(),
        eventReport.secondsDelay());
  }

  JNIEXPORT jlong JNICALL
  Java_app_rive_runtime_kotlin_core_StateMachineInstance_cppSMIInputByIndex(
      JNIEnv*,
      jobject,
      jlong ref,
      jint index)
  {
    auto stateMachineInstance = reinterpret_cast<rive::StateMachineInstance*>(
        ref);

    return (jlong)stateMachineInstance->input(index);
  }

  JNIEXPORT jint JNICALL
  Java_app_rive_runtime_kotlin_core_StateMachineInstance_cppInputCount(
      JNIEnv*,
      jobject,
      jlong ref)
  {
    auto stateMachineInstance = reinterpret_cast<rive::StateMachineInstance*>(
        ref);
    return SizeTToInt(stateMachineInstance->inputCount());
  }

  // ANIMATION
  JNIEXPORT jstring JNICALL
  Java_app_rive_runtime_kotlin_core_StateMachineInstance_cppName(
      JNIEnv* env,
      jobject,
      jlong ref)
  {
    auto stateMachineInstance = reinterpret_cast<rive::StateMachineInstance*>(
        ref);
    return MakeJString(env, stateMachineInstance->stateMachine()->name())
        .release();
  }

  JNIEXPORT jint JNICALL
  Java_app_rive_runtime_kotlin_core_StateMachineInstance_cppLayerCount(
      JNIEnv*,
      jobject,
      jlong ref)
  {
    auto stateMachineInstance = reinterpret_cast<rive::StateMachineInstance*>(
        ref);
    return (jint)stateMachineInstance->stateMachine()->layerCount();
  }

  JNIEXPORT jboolean JNICALL
  Java_app_rive_runtime_kotlin_core_StateMachineInstance_cppPointerDown(
      JNIEnv*,
      jobject,
      jlong ref,
      jint pointerID,
      jfloat x,
      jfloat y)
  {
    auto stateMachineInstance = reinterpret_cast<rive::StateMachineInstance*>(
        ref);
    return stateMachineInstance->pointerDown(rive::Vec2D(x, y), pointerID) !=
           rive::HitResult::none;
  }

  JNIEXPORT void JNICALL
  Java_app_rive_runtime_kotlin_core_StateMachineInstance_cppPointerMove(
      JNIEnv*,
      jobject,
      jlong ref,
      jint pointerID,
      jfloat x,
      jfloat y)
  {
    auto stateMachineInstance = reinterpret_cast<rive::StateMachineInstance*>(
        ref);
    stateMachineInstance->pointerMove(rive::Vec2D(x, y), 0.0f, pointerID);
  }

  JNIEXPORT jboolean JNICALL
  Java_app_rive_runtime_kotlin_core_StateMachineInstance_cppPointerUp(
      JNIEnv*,
      jobject,
      jlong ref,
      jint pointerID,
      jfloat x,
      jfloat y)
  {
    auto stateMachineInstance = reinterpret_cast<rive::StateMachineInstance*>(
        ref);
    return stateMachineInstance->pointerUp(rive::Vec2D(x, y), pointerID) !=
           rive::HitResult::none;
  }

  JNIEXPORT void JNICALL
  Java_app_rive_runtime_kotlin_core_StateMachineInstance_cppPointerExit(
      JNIEnv*,
      jobject,
      jlong ref,
      jint pointerID,
      jfloat x,
      jfloat y)
  {
    auto stateMachineInstance = reinterpret_cast<rive::StateMachineInstance*>(
        ref);
    stateMachineInstance->pointerExit(rive::Vec2D(x, y), pointerID);
  }

  JNIEXPORT void JNICALL
  Java_app_rive_runtime_kotlin_core_StateMachineInstance_cppCanLockPointer(
      JNIEnv*,
      jobject,
      jlong ref,
      jboolean value)
  {
    auto stateMachineInstance = reinterpret_cast<rive::StateMachineInstance*>(
        ref);
    stateMachineInstance->canLockPointer(value == JNI_TRUE);
  }

  // Returns -1 when no pointer is wanted.
  JNIEXPORT jint JNICALL
  Java_app_rive_runtime_kotlin_core_StateMachineInstance_cppPointerLockWanted(
      JNIEnv*,
      jobject,
      jlong ref)
  {
    auto stateMachineInstance = reinterpret_cast<rive::StateMachineInstance*>(
        ref);
    auto state = stateMachineInstance->pointerLockState();
    return state.wanted ? state.pointerId : -1;
  }

  JNIEXPORT void JNICALL
  Java_app_rive_runtime_kotlin_core_StateMachineInstance_cppPointerLockChanged(
      JNIEnv*,
      jobject,
      jlong ref,
      jboolean locked)
  {
    auto stateMachineInstance = reinterpret_cast<rive::StateMachineInstance*>(
        ref);
    stateMachineInstance->pointerLockChanged(locked == JNI_TRUE);
  }

  JNIEXPORT void JNICALL
  Java_app_rive_runtime_kotlin_core_StateMachineInstance_cppPointerMoveRelative(
      JNIEnv*,
      jobject,
      jlong ref,
      jint pointerID,
      jfloat x,
      jfloat y)
  {
    auto stateMachineInstance = reinterpret_cast<rive::StateMachineInstance*>(
        ref);
    stateMachineInstance->pointerMoveRelative(
        rive::Vec2D(x, y),
        0.0f,
        pointerID);
  }

  JNIEXPORT void JNICALL
  Java_app_rive_runtime_kotlin_core_StateMachineInstance_cppSetViewModelInstance(
      JNIEnv*,
      jobject,
      jlong ref,
      jlong viewModelInstanceRef)
  {
    auto stateMachine = reinterpret_cast<rive::StateMachineInstance*>(ref);
    auto instance = reinterpret_cast<rive::ViewModelInstanceRuntime*>(
        viewModelInstanceRef);
    stateMachine->bindViewModelInstance(instance->instance());
  }

  JNIEXPORT void JNICALL
  Java_app_rive_runtime_kotlin_core_StateMachineInstance_cppDelete(
      JNIEnv*,
      jobject,
      jlong ref)
  {
    auto stateMachineInstance = reinterpret_cast<rive::StateMachineInstance*>(
        ref);
    delete stateMachineInstance;
  }

#ifdef __cplusplus
}
#endif
