/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 *  Comprehensive C/C++ Native Modding, Reverse-Engineering & IntelliSense Engine.
 */

package com.tom.rv2ide.editor.language.treesitter

import android.os.Bundle
import com.tom.rv2ide.editor.language.CompletionCancelChecker
import com.tom.rv2ide.editor.language.CommonCompletionProvider
import com.tom.rv2ide.editor.language.utils.CompletionHelper
import com.tom.rv2ide.editor.language.utils.LanguageIntelliSenseBooster
import com.tom.rv2ide.lsp.api.ILanguageServer
import com.tom.rv2ide.lsp.models.CompletionItem
import com.tom.rv2ide.lsp.models.CompletionItemKind
import com.tom.rv2ide.lsp.models.InsertTextFormat
import io.github.rosemoe.sora.lang.completion.CompletionPublisher
import io.github.rosemoe.sora.text.CharPosition
import io.github.rosemoe.sora.text.ContentReference
import java.nio.file.Paths
import java.util.Locale

/**
 * High-performance, offline-first C/C++ IntelliSense provider tailored for
 * Android NDK, Native Modding, Game Engines (UE4SS, Unity IL2CPP),
 * Hooking (Dobby, ByteHook, xHook), Dear ImGui, OpenGL ES, EGL, and Vulkan.
 */
object CppAutoComplete {

  data class CppCandidate(
      val label: String,
      val insertText: String,
      val detail: String,
      val kind: CompletionItemKind = CompletionItemKind.FUNCTION,
      val category: String = "General"
  )

  // 1. C Standard Library & POSIX
  private val C_STANDARD = listOf(
      CppCandidate("#include <stdio.h>", "#include <stdio.h>\n", "C Standard I/O Header", CompletionItemKind.MODULE, "C"),
      CppCandidate("#include <stdlib.h>", "#include <stdlib.h>\n", "C General Utilities Header", CompletionItemKind.MODULE, "C"),
      CppCandidate("#include <string.h>", "#include <string.h>\n", "C String Manipulation Header", CompletionItemKind.MODULE, "C"),
      CppCandidate("#include <stdint.h>", "#include <stdint.h>\n", "Exact-width integer types", CompletionItemKind.MODULE, "C"),
      CppCandidate("#include <stdbool.h>", "#include <stdbool.h>\n", "Boolean type definitions", CompletionItemKind.MODULE, "C"),
      CppCandidate("#include <math.h>", "#include <math.h>\n", "Mathematical functions", CompletionItemKind.MODULE, "C"),
      CppCandidate("#include <time.h>", "#include <time.h>\n", "Date and time functions", CompletionItemKind.MODULE, "C"),
      CppCandidate("#include <errno.h>", "#include <errno.h>\n", "System error number definitions", CompletionItemKind.MODULE, "C"),
      CppCandidate("#include <pthread.h>", "#include <pthread.h>\n", "POSIX threads interface", CompletionItemKind.MODULE, "C"),
      CppCandidate("#include <unistd.h>", "#include <unistd.h>\n", "POSIX standard symbolic constants & types", CompletionItemKind.MODULE, "C"),
      CppCandidate("#include <fcntl.h>", "#include <fcntl.h>\n", "File control options", CompletionItemKind.MODULE, "C"),
      CppCandidate("#include <sys/mman.h>", "#include <sys/mman.h>\n", "Memory management declarations", CompletionItemKind.MODULE, "C"),
      CppCandidate("#include <dlfcn.h>", "#include <dlfcn.h>\n", "Dynamic linking interface", CompletionItemKind.MODULE, "C"),
      CppCandidate("printf", "printf(\"fmt\\n\");", "int printf(const char *format, ...)", CompletionItemKind.FUNCTION, "C"),
      CppCandidate("sprintf", "sprintf(buffer, \"fmt\", ...);", "int sprintf(char *str, const char *format, ...)", CompletionItemKind.FUNCTION, "C"),
      CppCandidate("snprintf", "snprintf(buffer, sizeof(buffer), \"fmt\", ...);", "int snprintf(char *str, size_t size, const char *format, ...)", CompletionItemKind.FUNCTION, "C"),
      CppCandidate("malloc", "malloc(sizeof(type));", "void* malloc(size_t size)", CompletionItemKind.FUNCTION, "C"),
      CppCandidate("calloc", "calloc(count, sizeof(type));", "void* calloc(size_t num, size_t size)", CompletionItemKind.FUNCTION, "C"),
      CppCandidate("realloc", "realloc(ptr, new_size);", "void* realloc(void *ptr, size_t size)", CompletionItemKind.FUNCTION, "C"),
      CppCandidate("free", "free(ptr);", "void free(void *ptr)", CompletionItemKind.FUNCTION, "C"),
      CppCandidate("memcpy", "memcpy(dest, src, size);", "void* memcpy(void *dest, const void *src, size_t n)", CompletionItemKind.FUNCTION, "C"),
      CppCandidate("memset", "memset(ptr, 0, size);", "void* memset(void *ptr, int value, size_t num)", CompletionItemKind.FUNCTION, "C"),
      CppCandidate("memmove", "memmove(dest, src, size);", "void* memmove(void *dest, const void *src, size_t n)", CompletionItemKind.FUNCTION, "C"),
      CppCandidate("strcmp", "strcmp(str1, str2)", "int strcmp(const char *str1, const char *str2)", CompletionItemKind.FUNCTION, "C"),
      CppCandidate("strncmp", "strncmp(str1, str2, n)", "int strncmp(const char *str1, const char *str2, size_t n)", CompletionItemKind.FUNCTION, "C"),
      CppCandidate("strlen", "strlen(str)", "size_t strlen(const char *str)", CompletionItemKind.FUNCTION, "C"),
      CppCandidate("strstr", "strstr(haystack, needle)", "char* strstr(const char *haystack, const char *needle)", CompletionItemKind.FUNCTION, "C"),
      CppCandidate("mmap", "mmap(NULL, length, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);", "void* mmap(void *addr, size_t length, int prot, int flags, int fd, off_t offset)", CompletionItemKind.FUNCTION, "C"),
      CppCandidate("mprotect", "mprotect(addr, length, PROT_READ | PROT_WRITE | PROT_EXEC);", "int mprotect(void *addr, size_t len, int prot)", CompletionItemKind.FUNCTION, "C"),
      CppCandidate("munmap", "munmap(addr, length);", "int munmap(void *addr, size_t length)", CompletionItemKind.FUNCTION, "C")
  )

  // 2. C++ Standard Library & Modern C++
  private val CPP_STL = listOf(
      CppCandidate("#include <iostream>", "#include <iostream>\n", "C++ Standard Stream I/O", CompletionItemKind.MODULE, "STL"),
      CppCandidate("#include <vector>", "#include <vector>\n", "C++ Dynamic Array Container", CompletionItemKind.MODULE, "STL"),
      CppCandidate("#include <string>", "#include <string>\n", "C++ String Class", CompletionItemKind.MODULE, "STL"),
      CppCandidate("#include <map>", "#include <map>\n", "C++ Ordered Associative Map", CompletionItemKind.MODULE, "STL"),
      CppCandidate("#include <unordered_map>", "#include <unordered_map>\n", "C++ Hash Table Map", CompletionItemKind.MODULE, "STL"),
      CppCandidate("#include <memory>", "#include <memory>\n", "C++ Smart Pointers Header", CompletionItemKind.MODULE, "STL"),
      CppCandidate("#include <algorithm>", "#include <algorithm>\n", "C++ Standard Algorithms", CompletionItemKind.MODULE, "STL"),
      CppCandidate("#include <thread>", "#include <thread>\n", "C++ Multi-threading Header", CompletionItemKind.MODULE, "STL"),
      CppCandidate("#include <mutex>", "#include <mutex>\n", "C++ Mutex & Locks Header", CompletionItemKind.MODULE, "STL"),
      CppCandidate("#include <chrono>", "#include <chrono>\n", "C++ Time Utilities", CompletionItemKind.MODULE, "STL"),
      CppCandidate("#include <functional>", "#include <functional>\n", "Function objects & callbacks", CompletionItemKind.MODULE, "STL"),
      CppCandidate("std::vector", "std::vector<int>", "template<class T> class vector", CompletionItemKind.CLASS, "STL"),
      CppCandidate("std::string", "std::string", "typedef basic_string<char> string", CompletionItemKind.CLASS, "STL"),
      CppCandidate("std::map", "std::map<std::string, int>", "template<class Key, class T> class map", CompletionItemKind.CLASS, "STL"),
      CppCandidate("std::unordered_map", "std::unordered_map<std::string, int>", "template<class Key, class T> class unordered_map", CompletionItemKind.CLASS, "STL"),
      CppCandidate("std::unique_ptr", "std::unique_ptr<type>", "template<class T> class unique_ptr", CompletionItemKind.CLASS, "STL"),
      CppCandidate("std::make_unique", "std::make_unique<type>()", "template<class T, class... Args> unique_ptr<T> make_unique(Args&&...)", CompletionItemKind.FUNCTION, "STL"),
      CppCandidate("std::shared_ptr", "std::shared_ptr<type>", "template<class T> class shared_ptr", CompletionItemKind.CLASS, "STL"),
      CppCandidate("std::make_shared", "std::make_shared<type>()", "template<class T, class... Args> shared_ptr<T> make_shared(Args&&...)", CompletionItemKind.FUNCTION, "STL"),
      CppCandidate("std::move", "std::move(obj)", "constexpr remove_reference_t<T>&& move(T&& t) noexcept", CompletionItemKind.FUNCTION, "STL"),
      CppCandidate("std::cout", "std::cout << \"Output\" << std::endl;", "extern ostream cout", CompletionItemKind.VARIABLE, "STL"),
      CppCandidate("std::endl", "std::endl", "ostream& endl(ostream& os)", CompletionItemKind.FUNCTION, "STL"),
      CppCandidate("std::lock_guard", "std::lock_guard<std::mutex> lock(mtx);", "template<class Mutex> class lock_guard", CompletionItemKind.CLASS, "STL"),
      CppCandidate("std::thread", "std::thread t([]() {\n    // thread work\n});\nt.detach();", "class thread", CompletionItemKind.CLASS, "STL"),
      CppCandidate("std::find", "std::find(vec.begin(), vec.end(), val)", "InputIt find(InputIt first, InputIt last, const T& value)", CompletionItemKind.FUNCTION, "STL"),
      CppCandidate("std::sort", "std::sort(vec.begin(), vec.end());", "void sort(RandomIt first, RandomIt last)", CompletionItemKind.FUNCTION, "STL")
  )

  // 3. Android NDK Core APIs
  private val NDK_CORE = listOf(
      CppCandidate("#include <android/log.h>", "#include <android/log.h>\n", "Android Native Logging API", CompletionItemKind.MODULE, "NDK"),
      CppCandidate("#include <android/asset_manager.h>", "#include <android/asset_manager.h>\n", "Android Asset Access API", CompletionItemKind.MODULE, "NDK"),
      CppCandidate("#include <android/asset_manager_jni.h>", "#include <android/asset_manager_jni.h>\n", "AAssetManager JNI Bridge", CompletionItemKind.MODULE, "NDK"),
      CppCandidate("#include <android/native_window.h>", "#include <android/native_window.h>\n", "Native Window ANativeWindow API", CompletionItemKind.MODULE, "NDK"),
      CppCandidate("#include <android/native_window_jni.h>", "#include <android/native_window_jni.h>\n", "ANativeWindow JNI Bridge", CompletionItemKind.MODULE, "NDK"),
      CppCandidate("#include <android/bitmap.h>", "#include <android/bitmap.h>\n", "Android Bitmap Pixel Access API", CompletionItemKind.MODULE, "NDK"),
      CppCandidate("__android_log_print", "__android_log_print(ANDROID_LOG_INFO, \"LOG_TAG\", \"Message: %d\", 123);", "int __android_log_print(int prio, const char *tag, const char *fmt, ...)", CompletionItemKind.FUNCTION, "NDK"),
      CppCandidate("__android_log_write", "__android_log_write(ANDROID_LOG_DEBUG, \"LOG_TAG\", \"Message\");", "int __android_log_write(int prio, const char *tag, const char *text)", CompletionItemKind.FUNCTION, "NDK"),
      CppCandidate("ANDROID_LOG_INFO", "ANDROID_LOG_INFO", "android_LogPriority: Informational", CompletionItemKind.ENUM, "NDK"),
      CppCandidate("ANDROID_LOG_DEBUG", "ANDROID_LOG_DEBUG", "android_LogPriority: Debug", CompletionItemKind.ENUM, "NDK"),
      CppCandidate("ANDROID_LOG_ERROR", "ANDROID_LOG_ERROR", "android_LogPriority: Error", CompletionItemKind.ENUM, "NDK"),
      CppCandidate("ANDROID_LOG_WARN", "ANDROID_LOG_WARN", "android_LogPriority: Warning", CompletionItemKind.ENUM, "NDK"),
      CppCandidate("AAssetManager_fromJava", "AAssetManager* mgr = AAssetManager_fromJava(env, assetManagerObject);", "AAssetManager* AAssetManager_fromJava(JNIEnv* env, jobject assetManager)", CompletionItemKind.FUNCTION, "NDK"),
      CppCandidate("AAssetManager_open", "AAsset* asset = AAssetManager_open(mgr, \"filename\", AASSET_MODE_BUFFER);", "AAsset* AAssetManager_open(AAssetManager* mgr, const char* filename, int mode)", CompletionItemKind.FUNCTION, "NDK"),
      CppCandidate("AAsset_read", "AAsset_read(asset, buf, count);", "int AAsset_read(AAsset* asset, void* buf, size_t count)", CompletionItemKind.FUNCTION, "NDK"),
      CppCandidate("AAsset_close", "AAsset_close(asset);", "void AAsset_close(AAsset* asset)", CompletionItemKind.FUNCTION, "NDK"),
      CppCandidate("ANativeWindow_fromSurface", "ANativeWindow* win = ANativeWindow_fromSurface(env, surfaceObject);", "ANativeWindow* ANativeWindow_fromSurface(JNIEnv* env, jobject surface)", CompletionItemKind.FUNCTION, "NDK"),
      CppCandidate("ANativeWindow_release", "ANativeWindow_release(win);", "void ANativeWindow_release(ANativeWindow* window)", CompletionItemKind.FUNCTION, "NDK"),
      CppCandidate("AndroidBitmap_getInfo", "AndroidBitmap_getInfo(env, bitmap, &info);", "int AndroidBitmap_getInfo(JNIEnv* env, jobject jbitmap, AndroidBitmapInfo* info)", CompletionItemKind.FUNCTION, "NDK"),
      CppCandidate("AndroidBitmap_lockPixels", "AndroidBitmap_lockPixels(env, bitmap, &pixels);", "int AndroidBitmap_lockPixels(JNIEnv* env, jobject jbitmap, void** addrPtr)", CompletionItemKind.FUNCTION, "NDK"),
      CppCandidate("AndroidBitmap_unlockPixels", "AndroidBitmap_unlockPixels(env, bitmap);", "int AndroidBitmap_unlockPixels(JNIEnv* env, jobject jbitmap)", CompletionItemKind.FUNCTION, "NDK")
  )

  // 4. JNI & JavaVM
  private val JNI_CATALOG = listOf(
      CppCandidate("#include <jni.h>", "#include <jni.h>\n", "Java Native Interface Header", CompletionItemKind.MODULE, "JNI"),
      CppCandidate("JNIEnv*", "JNIEnv* env", "Pointer to JNI environment", CompletionItemKind.CLASS, "JNI"),
      CppCandidate("JavaVM*", "JavaVM* vm", "Pointer to Java Virtual Machine", CompletionItemKind.CLASS, "JNI"),
      CppCandidate("JNIEXPORT", "JNIEXPORT", "JNI export function attribute", CompletionItemKind.KEYWORD, "JNI"),
      CppCandidate("JNICALL", "JNICALL", "JNI calling convention attribute", CompletionItemKind.KEYWORD, "JNI"),
      CppCandidate("env->FindClass", "jclass clazz = env->FindClass(\"com/example/MyClass\");", "jclass FindClass(const char *name)", CompletionItemKind.FUNCTION, "JNI"),
      CppCandidate("env->GetMethodID", "jmethodID mid = env->GetMethodID(clazz, \"methodName\", \"()V\");", "jmethodID GetMethodID(jclass clazz, const char *name, const char *sig)", CompletionItemKind.FUNCTION, "JNI"),
      CppCandidate("env->GetStaticMethodID", "jmethodID mid = env->GetStaticMethodID(clazz, \"methodName\", \"()V\");", "jmethodID GetStaticMethodID(jclass clazz, const char *name, const char *sig)", CompletionItemKind.FUNCTION, "JNI"),
      CppCandidate("env->CallVoidMethod", "env->CallVoidMethod(obj, mid);", "void CallVoidMethod(jobject obj, jmethodID methodID, ...)", CompletionItemKind.FUNCTION, "JNI"),
      CppCandidate("env->CallObjectMethod", "jobject res = env->CallObjectMethod(obj, mid);", "jobject CallObjectMethod(jobject obj, jmethodID methodID, ...)", CompletionItemKind.FUNCTION, "JNI"),
      CppCandidate("env->CallIntMethod", "jint val = env->CallIntMethod(obj, mid);", "jint CallIntMethod(jobject obj, jmethodID methodID, ...)", CompletionItemKind.FUNCTION, "JNI"),
      CppCandidate("env->CallBooleanMethod", "jboolean b = env->CallBooleanMethod(obj, mid);", "jboolean CallBooleanMethod(jobject obj, jmethodID methodID, ...)", CompletionItemKind.FUNCTION, "JNI"),
      CppCandidate("env->GetStringUTFChars", "const char* str = env->GetStringUTFChars(jstr, nullptr);\n// use str\nenv->ReleaseStringUTFChars(jstr, str);", "const char* GetStringUTFChars(jstring string, jboolean *isCopy)", CompletionItemKind.FUNCTION, "JNI"),
      CppCandidate("env->ReleaseStringUTFChars", "env->ReleaseStringUTFChars(jstr, str);", "void ReleaseStringUTFChars(jstring string, const char *utf)", CompletionItemKind.FUNCTION, "JNI"),
      CppCandidate("env->NewStringUTF", "jstring jstr = env->NewStringUTF(\"Hello from native\");", "jstring NewStringUTF(const char *bytes)", CompletionItemKind.FUNCTION, "JNI"),
      CppCandidate("env->NewByteArray", "jbyteArray arr = env->NewByteArray(size);", "jbyteArray NewByteArray(jsize length)", CompletionItemKind.FUNCTION, "JNI"),
      CppCandidate("env->GetByteArrayElements", "jbyte* data = env->GetByteArrayElements(arr, nullptr);", "jbyte* GetByteArrayElements(jbyteArray array, jboolean *isCopy)", CompletionItemKind.FUNCTION, "JNI"),
      CppCandidate("env->ReleaseByteArrayElements", "env->ReleaseByteArrayElements(arr, data, 0);", "void ReleaseByteArrayElements(jbyteArray array, jbyte *elems, jint mode)", CompletionItemKind.FUNCTION, "JNI"),
      CppCandidate("env->GetArrayLength", "jsize len = env->GetArrayLength(arr);", "jsize GetArrayLength(jarray array)", CompletionItemKind.FUNCTION, "JNI"),
      CppCandidate("env->GetJavaVM", "JavaVM* vm = nullptr;\nenv->GetJavaVM(&vm);", "jint GetJavaVM(JavaVM **vm)", CompletionItemKind.FUNCTION, "JNI"),
      CppCandidate("env->ExceptionCheck", "if (env->ExceptionCheck()) {\n    env->ExceptionDescribe();\n    env->ExceptionClear();\n}", "jboolean ExceptionCheck()", CompletionItemKind.FUNCTION, "JNI")
  )

  // 5. Native Hooking Frameworks (Dobby, ByteHook, xHook)
  private val NATIVE_HOOKING = listOf(
      CppCandidate("#include <dobby.h>", "#include <dobby.h>\n", "Dobby Inline Hooking Framework Header", CompletionItemKind.MODULE, "Hooking"),
      CppCandidate("DobbyHook", "DobbyHook((void*)target_func, (void*)hook_func, (void**)&orig_func);", "int DobbyHook(void *function_address, void *replace_call, void **origin_call)", CompletionItemKind.FUNCTION, "Hooking"),
      CppCandidate("DobbyDestroy", "DobbyDestroy((void*)target_func);", "int DobbyDestroy(void *function_address)", CompletionItemKind.FUNCTION, "Hooking"),
      CppCandidate("DobbySymbolResolver", "void* sym = DobbySymbolResolver(nullptr, \"symbol_name\");", "void* DobbySymbolResolver(const char *image_name, const char *symbol_name)", CompletionItemKind.FUNCTION, "Hooking"),
      CppCandidate("DobbyImportTableReplace", "DobbyImportTableReplace(image_name, symbol_name, fake_func, &orig_func);", "int DobbyImportTableReplace(char *image_name, char *symbol_name, void *fake_func, void **orig_func)", CompletionItemKind.FUNCTION, "Hooking"),
      CppCandidate("#include <bytehook.h>", "#include <bytehook.h>\n", "ByteHook PLT Hook Framework Header", CompletionItemKind.MODULE, "Hooking"),
      CppCandidate("bytehook_init", "bytehook_init(BYTEHOOK_MODE_AUTOMATIC, false);", "int bytehook_init(int mode, bool debug)", CompletionItemKind.FUNCTION, "Hooking"),
      CppCandidate("bytehook_hook_single", "bytehook_hook_single(\"libtarget.so\", nullptr, \"target_sym\", (void*)proxy_func, hook_callback, nullptr);", "bytehook_stub_t bytehook_hook_single(...)", CompletionItemKind.FUNCTION, "Hooking"),
      CppCandidate("bytehook_hook_all", "bytehook_hook_all(nullptr, \"target_sym\", (void*)proxy_func, hook_callback, nullptr);", "bytehook_stub_t bytehook_hook_all(...)", CompletionItemKind.FUNCTION, "Hooking"),
      CppCandidate("bytehook_unhook", "bytehook_unhook(stub);", "int bytehook_unhook(bytehook_stub_t stub)", CompletionItemKind.FUNCTION, "Hooking"),
      CppCandidate("#include <xhook.h>", "#include <xhook.h>\n", "xHook PLT Hooking Framework Header", CompletionItemKind.MODULE, "Hooking"),
      CppCandidate("xhook_register", "xhook_register(\".*\\\\.so$\", \"target_symbol\", (void*)my_func, (void**)&orig_func);", "int xhook_register(const char *pathname_regex_str, const char *symbol, void *new_func, void **old_func)", CompletionItemKind.FUNCTION, "Hooking"),
      CppCandidate("xhook_refresh", "xhook_refresh(0);", "int xhook_refresh(int async)", CompletionItemKind.FUNCTION, "Hooking"),
      CppCandidate("xhook_clear", "xhook_clear();", "void xhook_clear()", CompletionItemKind.FUNCTION, "Hooking")
  )

  // 6. Unreal Engine & UE4SS Modding
  private val UNREAL_UE4SS = listOf(
      CppCandidate("#include <Unreal/UObject.hpp>", "#include <Unreal/UObject.hpp>\n", "UE4SS Unreal UObject Header", CompletionItemKind.MODULE, "Unreal"),
      CppCandidate("#include <Unreal/UFunction.hpp>", "#include <Unreal/UFunction.hpp>\n", "UE4SS Unreal UFunction Header", CompletionItemKind.MODULE, "Unreal"),
      CppCandidate("#include <Unreal/World.hpp>", "#include <Unreal/World.hpp>\n", "UE4SS Unreal UWorld Header", CompletionItemKind.MODULE, "Unreal"),
      CppCandidate("#include <Mod/CppUserModBase.hpp>", "#include <Mod/CppUserModBase.hpp>\n", "UE4SS C++ Mod Base Header", CompletionItemKind.MODULE, "Unreal"),
      CppCandidate("UObject*", "UObject* obj = nullptr;", "Unreal base object pointer", CompletionItemKind.CLASS, "Unreal"),
      CppCandidate("UFunction*", "UFunction* fn = nullptr;", "Unreal reflected function pointer", CompletionItemKind.CLASS, "Unreal"),
      CppCandidate("UWorld*", "UWorld* world = UWorld::GetWorld();", "Unreal Engine world pointer", CompletionItemKind.CLASS, "Unreal"),
      CppCandidate("ProcessEvent", "obj->ProcessEvent(func, params);", "void ProcessEvent(UFunction* Function, void* Parms)", CompletionItemKind.FUNCTION, "Unreal"),
      CppCandidate("StaticFindObject", "UObject* obj = UObjectGlobals::StaticFindObject(nullptr, nullptr, STR(\"/Script/Engine.Actor\"));", "UObject* StaticFindObject(UClass* Class, UObject* InOuter, const TCHAR* Name)", CompletionItemKind.FUNCTION, "Unreal"),
      CppCandidate("FName", "FName name = FName(STR(\"MyName\"));", "Unreal Engine Fast Name identifier", CompletionItemKind.CLASS, "Unreal"),
      CppCandidate("FString", "FString str = FString(STR(\"MyString\"));", "Unreal Engine Dynamic String class", CompletionItemKind.CLASS, "Unreal"),
      CppCandidate("FVector", "FVector pos(0.0f, 0.0f, 0.0f);", "Unreal 3D Vector (X, Y, Z)", CompletionItemKind.CLASS, "Unreal"),
      CppCandidate("FRotator", "FRotator rot(0.0f, 0.0f, 0.0f);", "Unreal Euler Rotator (Pitch, Yaw, Roll)", CompletionItemKind.CLASS, "Unreal"),
      CppCandidate("CppUserModBase", "class MyMod : public RC::CppUserModBase {\npublic:\n    MyMod() : CppUserModBase() {\n        ModName = STR(\"MyNativeMod\");\n        ModVersion = STR(\"1.0\");\n    }\n};", "UE4SS Native Mod Base Class", CompletionItemKind.CLASS, "Unreal")
  )

  // 7. Unity & IL2CPP Modding & Reverse-Engineering
  private val UNITY_IL2CPP = listOf(
      CppCandidate("il2cpp_domain_get", "Il2CppDomain* domain = il2cpp_domain_get();", "Il2CppDomain* il2cpp_domain_get()", CompletionItemKind.FUNCTION, "IL2CPP"),
      CppCandidate("il2cpp_thread_attach", "il2cpp_thread_attach(domain);", "Il2CppThread* il2cpp_thread_attach(Il2CppDomain *domain)", CompletionItemKind.FUNCTION, "IL2CPP"),
      CppCandidate("il2cpp_domain_assembly_open", "const Il2CppAssembly* assembly = il2cpp_domain_assembly_open(domain, \"Assembly-CSharp\");", "const Il2CppAssembly* il2cpp_domain_assembly_open(Il2CppDomain* domain, const char* name)", CompletionItemKind.FUNCTION, "IL2CPP"),
      CppCandidate("il2cpp_assembly_get_image", "const Il2CppImage* image = il2cpp_assembly_get_image(assembly);", "const Il2CppImage* il2cpp_assembly_get_image(const Il2CppAssembly *assembly)", CompletionItemKind.FUNCTION, "IL2CPP"),
      CppCandidate("il2cpp_class_from_name", "Il2CppClass* clazz = il2cpp_class_from_name(image, \"Namespace\", \"ClassName\");", "Il2CppClass* il2cpp_class_from_name(const Il2CppImage* image, const char* namespaze, const char *name)", CompletionItemKind.FUNCTION, "IL2CPP"),
      CppCandidate("il2cpp_class_get_method_from_name", "const MethodInfo* method = il2cpp_class_get_method_from_name(clazz, \"MethodName\", param_count);", "const MethodInfo* il2cpp_class_get_method_from_name(Il2CppClass *klass, const char* name, int argsCount)", CompletionItemKind.FUNCTION, "IL2CPP"),
      CppCandidate("il2cpp_class_get_field_from_name", "FieldInfo* field = il2cpp_class_get_field_from_name(clazz, \"fieldName\");", "FieldInfo* il2cpp_class_get_field_from_name(Il2CppClass *klass, const char* name)", CompletionItemKind.FUNCTION, "IL2CPP"),
      CppCandidate("il2cpp_field_get_value", "il2cpp_field_get_value(instance, field, &outVal);", "void il2cpp_field_get_value(Il2CppObject *obj, FieldInfo *field, void *value)", CompletionItemKind.FUNCTION, "IL2CPP"),
      CppCandidate("il2cpp_field_set_value", "il2cpp_field_set_value(instance, field, &newVal);", "void il2cpp_field_set_value(Il2CppObject *obj, FieldInfo *field, void *value)", CompletionItemKind.FUNCTION, "IL2CPP"),
      CppCandidate("il2cpp_runtime_invoke", "Il2CppObject* res = il2cpp_runtime_invoke(method, instance, params, nullptr);", "Il2CppObject* il2cpp_runtime_invoke(const MethodInfo *method, void *obj, void **params, Il2CppException **exc)", CompletionItemKind.FUNCTION, "IL2CPP"),
      CppCandidate("il2cpp_string_new", "Il2CppString* str = il2cpp_string_new(\"MyString\");", "Il2CppString* il2cpp_string_new(const char* str)", CompletionItemKind.FUNCTION, "IL2CPP"),
      CppCandidate("il2cpp_string_chars", "const Il2CppChar* chars = il2cpp_string_chars(str);", "Il2CppChar* il2cpp_string_chars(Il2CppString* str)", CompletionItemKind.FUNCTION, "IL2CPP"),
      CppCandidate("Il2CppClass*", "Il2CppClass* clazz", "IL2CPP Class reference pointer", CompletionItemKind.CLASS, "IL2CPP"),
      CppCandidate("MethodInfo*", "const MethodInfo* method", "IL2CPP Method metadata reference pointer", CompletionItemKind.CLASS, "IL2CPP")
  )

  // 8. Dear ImGui (60+ APIs)
  private val DEAR_IMGUI = listOf(
      CppCandidate("#include <imgui.h>", "#include <imgui.h>\n", "Dear ImGui Core Header", CompletionItemKind.MODULE, "ImGui"),
      CppCandidate("ImGui::CreateContext", "ImGui::CreateContext();", "ImGuiContext* CreateContext(ImFontAtlas* shared_font_atlas)", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::DestroyContext", "ImGui::DestroyContext();", "void DestroyContext(ImGuiContext* ctx)", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::GetIO", "ImGuiIO& io = ImGui::GetIO();", "ImGuiIO& GetIO()", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::StyleColorsDark", "ImGui::StyleColorsDark();", "void StyleColorsDark(ImGuiStyle* dst)", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::NewFrame", "ImGui::NewFrame();", "void NewFrame()", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::Render", "ImGui::Render();", "void Render()", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::GetDrawData", "ImDrawData* drawData = ImGui::GetDrawData();", "ImDrawData* GetDrawData()", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::Begin", "ImGui::Begin(\"Window Title\");\n\nImGui::End();", "bool Begin(name, p_open, flags)", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::End", "ImGui::End();", "void End()", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::BeginChild", "ImGui::BeginChild(\"ChildID\", ImVec2(0, 0), true);\n\nImGui::EndChild();", "bool BeginChild(str_id, size, border, flags)", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::EndChild", "ImGui::EndChild();", "void EndChild()", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::Button", "ImGui::Button(\"Click Me\");", "bool Button(label, size)", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::SmallButton", "ImGui::SmallButton(\"Small\");", "bool SmallButton(label)", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::Checkbox", "ImGui::Checkbox(\"Active\", &bool_var);", "bool Checkbox(label, bool* v)", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::RadioButton", "ImGui::RadioButton(\"Option 1\", &selected, 0);", "bool RadioButton(label, active)", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::Text", "ImGui::Text(\"Text\");", "void Text(fmt, ...)", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::TextColored", "ImGui::TextColored(ImVec4(1, 0, 0, 1), \"Red Text\");", "void TextColored(col, fmt, ...)", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::TextDisabled", "ImGui::TextDisabled(\"Disabled\");", "void TextDisabled(fmt, ...)", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::TextWrapped", "ImGui::TextWrapped(\"Wrapped text\");", "void TextWrapped(fmt, ...)", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::LabelText", "ImGui::LabelText(\"Label\", \"Value\");", "void LabelText(label, fmt, ...)", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::InputText", "ImGui::InputText(\"Label\", buf, sizeof(buf));", "bool InputText(label, buf, buf_size, flags)", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::InputInt", "ImGui::InputInt(\"Int\", &int_var);", "bool InputInt(label, v, step, fast, flags)", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::InputFloat", "ImGui::InputFloat(\"Float\", &float_var);", "bool InputFloat(label, v, step, fast, format, flags)", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::SliderFloat", "ImGui::SliderFloat(\"Float\", &val, 0.0f, 1.0f);", "bool SliderFloat(label, v, min, max, format)", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::SliderInt", "ImGui::SliderInt(\"Int\", &val, 0, 100);", "bool SliderInt(label, v, min, max, format)", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::Combo", "ImGui::Combo(\"Combo\", &current_item, items, IM_ARRAYSIZE(items));", "bool Combo(label, current_item, items, items_count)", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::ColorEdit3", "ImGui::ColorEdit3(\"Color\", col3);", "bool ColorEdit3(label, col[3], flags)", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::ColorEdit4", "ImGui::ColorEdit4(\"Color\", col4);", "bool ColorEdit4(label, col[4], flags)", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::SameLine", "ImGui::SameLine();", "void SameLine(offset_from_start_x, spacing)", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::Separator", "ImGui::Separator();", "void Separator()", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::Spacing", "ImGui::Spacing();", "void Spacing()", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::BeginTabBar", "if (ImGui::BeginTabBar(\"TabBar\")) {\n    if (ImGui::BeginTabItem(\"Tab 1\")) {\n        ImGui::Text(\"Tab 1 content\");\n        ImGui::EndTabItem();\n    }\n    ImGui::EndTabBar();\n}", "bool BeginTabBar(str_id, flags)", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImGui::BeginTable", "if (ImGui::BeginTable(\"Table\", 3, ImGuiTableFlags_Borders)) {\n    ImGui::TableNextColumn(); ImGui::Text(\"C1\");\n    ImGui::TableNextColumn(); ImGui::Text(\"C2\");\n    ImGui::TableNextColumn(); ImGui::Text(\"C3\");\n    ImGui::EndTable();\n}", "bool BeginTable(str_id, columns, flags)", CompletionItemKind.FUNCTION, "ImGui"),
      CppCandidate("ImVec2", "ImVec2(100.0f, 50.0f)", "ImGui 2D Vector (X, Y)", CompletionItemKind.CLASS, "ImGui"),
      CppCandidate("ImVec4", "ImVec4(1.0f, 0.0f, 0.0f, 1.0f)", "ImGui 4D Vector (RGBA)", CompletionItemKind.CLASS, "ImGui")
  )

  // 9. OpenGL & OpenGL ES
  private val OPENGL_GLES = listOf(
      CppCandidate("#include <GLES2/gl2.h>", "#include <GLES2/gl2.h>\n", "OpenGL ES 2.0 Header", CompletionItemKind.MODULE, "OpenGL"),
      CppCandidate("#include <GLES3/gl3.h>", "#include <GLES3/gl3.h>\n", "OpenGL ES 3.0 Header", CompletionItemKind.MODULE, "OpenGL"),
      CppCandidate("glClearColor", "glClearColor(0.0f, 0.0f, 0.0f, 1.0f);", "void glClearColor(GLfloat red, GLfloat green, GLfloat blue, GLfloat alpha)", CompletionItemKind.FUNCTION, "OpenGL"),
      CppCandidate("glClear", "glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);", "void glClear(GLbitfield mask)", CompletionItemKind.FUNCTION, "OpenGL"),
      CppCandidate("glViewport", "glViewport(0, 0, width, height);", "void glViewport(GLint x, GLint y, GLsizei width, GLsizei height)", CompletionItemKind.FUNCTION, "OpenGL"),
      CppCandidate("glGenBuffers", "glGenBuffers(1, &vbo);", "void glGenBuffers(GLsizei n, GLuint *buffers)", CompletionItemKind.FUNCTION, "OpenGL"),
      CppCandidate("glBindBuffer", "glBindBuffer(GL_ARRAY_BUFFER, vbo);", "void glBindBuffer(GLenum target, GLuint buffer)", CompletionItemKind.FUNCTION, "OpenGL"),
      CppCandidate("glBufferData", "glBufferData(GL_ARRAY_BUFFER, sizeof(vertices), vertices, GL_STATIC_DRAW);", "void glBufferData(GLenum target, GLsizeiptr size, const void *data, GLenum usage)", CompletionItemKind.FUNCTION, "OpenGL"),
      CppCandidate("glCreateShader", "GLuint shader = glCreateShader(GL_VERTEX_SHADER);", "GLuint glCreateShader(GLenum type)", CompletionItemKind.FUNCTION, "OpenGL"),
      CppCandidate("glShaderSource", "glShaderSource(shader, 1, &source, nullptr);", "void glShaderSource(GLuint shader, GLsizei count, const GLchar *const*string, const GLint *length)", CompletionItemKind.FUNCTION, "OpenGL"),
      CppCandidate("glCompileShader", "glCompileShader(shader);", "void glCompileShader(GLuint shader)", CompletionItemKind.FUNCTION, "OpenGL"),
      CppCandidate("glCreateProgram", "GLuint program = glCreateProgram();", "GLuint glCreateProgram(void)", CompletionItemKind.FUNCTION, "OpenGL"),
      CppCandidate("glAttachShader", "glAttachShader(program, shader);", "void glAttachShader(GLuint program, GLuint shader)", CompletionItemKind.FUNCTION, "OpenGL"),
      CppCandidate("glLinkProgram", "glLinkProgram(program);", "void glLinkProgram(GLuint program)", CompletionItemKind.FUNCTION, "OpenGL"),
      CppCandidate("glUseProgram", "glUseProgram(program);", "void glUseProgram(GLuint program)", CompletionItemKind.FUNCTION, "OpenGL"),
      CppCandidate("glDrawArrays", "glDrawArrays(GL_TRIANGLES, 0, vertexCount);", "void glDrawArrays(GLenum mode, GLint first, GLsizei count)", CompletionItemKind.FUNCTION, "OpenGL"),
      CppCandidate("glDrawElements", "glDrawElements(GL_TRIANGLES, indexCount, GL_UNSIGNED_INT, nullptr);", "void glDrawElements(GLenum mode, GLsizei count, GLenum type, const void *indices)", CompletionItemKind.FUNCTION, "OpenGL")
  )

  // 10. EGL
  private val EGL_CATALOG = listOf(
      CppCandidate("#include <EGL/egl.h>", "#include <EGL/egl.h>\n", "Khronos EGL Native Platform Interface", CompletionItemKind.MODULE, "EGL"),
      CppCandidate("eglGetDisplay", "EGLDisplay display = eglGetDisplay(EGL_DEFAULT_DISPLAY);", "EGLDisplay eglGetDisplay(EGLNativeDisplayType display_id)", CompletionItemKind.FUNCTION, "EGL"),
      CppCandidate("eglInitialize", "eglInitialize(display, &major, &minor);", "EGLBoolean eglInitialize(EGLDisplay dpy, EGLint *major, EGLint *minor)", CompletionItemKind.FUNCTION, "EGL"),
      CppCandidate("eglChooseConfig", "eglChooseConfig(display, attribs, &config, 1, &numConfigs);", "EGLBoolean eglChooseConfig(EGLDisplay dpy, const EGLint *attrib_list, EGLConfig *configs, EGLint config_size, EGLint *num_config)", CompletionItemKind.FUNCTION, "EGL"),
      CppCandidate("eglCreateWindowSurface", "EGLSurface surface = eglCreateWindowSurface(display, config, nativeWindow, nullptr);", "EGLSurface eglCreateWindowSurface(EGLDisplay dpy, EGLConfig config, EGLNativeWindowType win, const EGLint *attrib_list)", CompletionItemKind.FUNCTION, "EGL"),
      CppCandidate("eglCreateContext", "EGLContext context = eglCreateContext(display, config, EGL_NO_CONTEXT, contextAttribs);", "EGLContext eglCreateContext(EGLDisplay dpy, EGLConfig config, EGLContext share_context, const EGLint *attrib_list)", CompletionItemKind.FUNCTION, "EGL"),
      CppCandidate("eglMakeCurrent", "eglMakeCurrent(display, surface, surface, context);", "EGLBoolean eglMakeCurrent(EGLDisplay dpy, EGLSurface draw, EGLSurface read, EGLContext ctx)", CompletionItemKind.FUNCTION, "EGL"),
      CppCandidate("eglSwapBuffers", "eglSwapBuffers(display, surface);", "EGLBoolean eglSwapBuffers(EGLDisplay dpy, EGLSurface surface)", CompletionItemKind.FUNCTION, "EGL")
  )

  // 11. Vulkan & Graphics Math (GLM)
  private val VULKAN_GLM = listOf(
      CppCandidate("#include <vulkan/vulkan.h>", "#include <vulkan/vulkan.h>\n", "Khronos Vulkan Header", CompletionItemKind.MODULE, "Vulkan"),
      CppCandidate("vkCreateInstance", "vkCreateInstance(&createInfo, nullptr, &instance);", "VkResult vkCreateInstance(const VkInstanceCreateInfo* pCreateInfo, const VkAllocationCallbacks* pAllocator, VkInstance* pInstance)", CompletionItemKind.FUNCTION, "Vulkan"),
      CppCandidate("vkCreateDevice", "vkCreateDevice(physicalDevice, &deviceCreateInfo, nullptr, &device);", "VkResult vkCreateDevice(VkPhysicalDevice physicalDevice, const VkDeviceCreateInfo* pCreateInfo, const VkAllocationCallbacks* pAllocator, VkDevice* pDevice)", CompletionItemKind.FUNCTION, "Vulkan"),
      CppCandidate("#include <glm/glm.hpp>", "#include <glm/glm.hpp>\n", "OpenGL Mathematics (GLM) Core", CompletionItemKind.MODULE, "GLM"),
      CppCandidate("#include <glm/gtc/matrix_transform.hpp>", "#include <glm/gtc/matrix_transform.hpp>\n", "GLM Matrix Transformations", CompletionItemKind.MODULE, "GLM"),
      CppCandidate("glm::vec2", "glm::vec2(0.0f, 0.0f)", "GLM 2-component vector", CompletionItemKind.CLASS, "GLM"),
      CppCandidate("glm::vec3", "glm::vec3(0.0f, 0.0f, 0.0f)", "GLM 3-component vector", CompletionItemKind.CLASS, "GLM"),
      CppCandidate("glm::vec4", "glm::vec4(0.0f, 0.0f, 0.0f, 1.0f)", "GLM 4-component vector", CompletionItemKind.CLASS, "GLM"),
      CppCandidate("glm::mat4", "glm::mat4(1.0f)", "GLM 4x4 Identity Matrix", CompletionItemKind.CLASS, "GLM"),
      CppCandidate("glm::perspective", "glm::mat4 proj = glm::perspective(glm::radians(45.0f), (float)width / (float)height, 0.1f, 100.0f);", "mat4 perspective(float fov, float aspect, float near, float far)", CompletionItemKind.FUNCTION, "GLM"),
      CppCandidate("glm::lookAt", "glm::mat4 view = glm::lookAt(eye, center, up);", "mat4 lookAt(vec3 const& eye, vec3 const& center, vec3 const& up)", CompletionItemKind.FUNCTION, "GLM")
  )

  // 12. Multi-Line Snippets & Production Templates
  private val TEMPLATES = listOf(
      CppCandidate(
          label = "jni_onload",
          insertText = """
JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* reserved) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv((void**)&env, JNI_VERSION_1_6) != JNI_OK) {
        return JNI_ERR;
    }
    // Register natives or initialize hooks here
    return JNI_VERSION_1_6;
}
""".trimIndent(),
          detail = "Complete JNI_OnLoad entrypoint boilerplate",
          kind = CompletionItemKind.SNIPPET,
          category = "Snippets"
      ),
      CppCandidate(
          label = "dobby_hook_func",
          insertText = """
static int (*orig_target_func)(int arg1);
static int hook_target_func(int arg1) {
    // Custom pre-hook inspection
    int result = orig_target_func(arg1);
    // Custom post-hook inspection
    return result;
}

void install_hook(void* target_address) {
    DobbyHook(target_address, (void*)hook_target_func, (void**)&orig_target_func);
}
""".trimIndent(),
          detail = "Complete Dobby function hook template",
          kind = CompletionItemKind.SNIPPET,
          category = "Snippets"
      ),
      CppCandidate(
          label = "read_maps_base",
          insertText = """
uintptr_t get_module_base(const char* module_name) {
    FILE* fp = fopen("/proc/self/maps", "rt");
    if (!fp) return 0;
    char line[512];
    uintptr_t base = 0;
    while (fgets(line, sizeof(line), fp)) {
        if (strstr(line, module_name)) {
            base = (uintptr_t)strtoul(line, nullptr, 16);
            break;
        }
    }
    fclose(fp);
    return base;
}
""".trimIndent(),
          detail = "Locate loaded library base address in /proc/self/maps",
          kind = CompletionItemKind.SNIPPET,
          category = "Snippets"
      )
  )

  // 13. KittyMemory & Android Memory Patching
  private val KITTY_MEMORY = listOf(
      CppCandidate("#include <KittyMemory/KittyMemory.h>", "#include <KittyMemory/KittyMemory.h>\n", "KittyMemory Runtime Memory Patcher", CompletionItemKind.MODULE, "KittyMemory"),
      CppCandidate("#include <KittyMemory/KittyScanner.h>", "#include <KittyMemory/KittyScanner.h>\n", "KittyScanner Pattern & Symbol Scanner", CompletionItemKind.MODULE, "KittyScanner"),
      CppCandidate("KittyMemory::getMapsMap", "ProcMap map = KittyMemory::getMapsMap(\"libtarget.so\");", "ProcMap getMapsMap(const std::string& name)", CompletionItemKind.FUNCTION, "KittyMemory"),
      CppCandidate("KittyMemory::memWrite", "KittyMemory::memWrite((void*)target_addr, &patchBytes, sizeof(patchBytes));", "bool memWrite(void* address, const void* buffer, size_t len)", CompletionItemKind.FUNCTION, "KittyMemory"),
      CppCandidate("KittyMemory::memRead", "KittyMemory::memRead((void*)target_addr, &buffer, sizeof(buffer));", "bool memRead(void* address, void* buffer, size_t len)", CompletionItemKind.FUNCTION, "KittyMemory"),
      CppCandidate("KittyMemory::setProtection", "KittyMemory::setProtection((void*)target_addr, length, PROT_READ | PROT_WRITE | PROT_EXEC);", "bool setProtection(void* address, size_t len, int prot)", CompletionItemKind.FUNCTION, "KittyMemory"),
      CppCandidate("KittyScanner::findSymbol", "uintptr_t sym = KittyScanner::findSymbol(\"libtarget.so\", \"symbol_name\");", "uintptr_t findSymbol(const std::string& lib, const std::string& symbol)", CompletionItemKind.FUNCTION, "KittyScanner"),
      CppCandidate("KittyScanner::findBytesFirst", "uintptr_t match = KittyScanner::findBytesFirst(\"libtarget.so\", \"48 89 5C 24\");", "uintptr_t findBytesFirst(const std::string& lib, const std::string& hex_pattern)", CompletionItemKind.FUNCTION, "KittyScanner")
  )

  // 14. Frida Hooking Scripting & Runtime Telemetry
  private val FRIDA_SNIPPETS = listOf(
      CppCandidate("Interceptor.attach", "Interceptor.attach(Module.findExportByName(\"libtarget.so\", \"target_func\"), {\n    onEnter: function(args) {\n        console.log(\"Arg0: \" + args[0]);\n    },\n    onLeave: function(retval) {\n        console.log(\"Return: \" + retval);\n    }\n});", "Frida Interceptor.attach template", CompletionItemKind.SNIPPET, "Frida"),
      CppCandidate("Java.perform", "Java.perform(function() {\n    var TargetClass = Java.use(\"com.example.app.TargetClass\");\n    TargetClass.targetMethod.implementation = function(arg) {\n        return this.targetMethod(arg);\n    };\n});", "Frida Java.perform hook template", CompletionItemKind.SNIPPET, "Frida"),
      CppCandidate("Module.findExportByName", "Module.findExportByName(\"libil2cpp.so\", \"il2cpp_init\")", "NativePointer Module.findExportByName(moduleName, exportName)", CompletionItemKind.FUNCTION, "Frida"),
      CppCandidate("Module.getBaseAddress", "Module.getBaseAddress(\"libil2cpp.so\")", "NativePointer Module.getBaseAddress(name)", CompletionItemKind.FUNCTION, "Frida")
  )

  // 15. Game Vehicle Physics & XML Modding (Farming Simulator / Unity Game Configs)
  private val GAME_MODDING_TEMPLATES = listOf(
      CppCandidate("torqueScale", "torqueScale=\"2.5\"", "Motor torque multiplier for vehicle tuning", CompletionItemKind.PROPERTY, "GameMod"),
      CppCandidate("forwardGear", "<forwardGear maxSpeed=\"60\" minSpeed=\"0\"/>", "Vehicle forward transmission gear ratio", CompletionItemKind.SNIPPET, "GameMod"),
      CppCandidate("workingWidth", "workingWidth=\"12.0\"", "Implement effective operational width (meters)", CompletionItemKind.PROPERTY, "GameMod"),
      CppCandidate("speedLimit", "speedLimit=\"45\"", "Maximum operational cruise/work speed limit (km/h)", CompletionItemKind.PROPERTY, "GameMod"),
      CppCandidate("capacity", "capacity=\"50000\"", "Fillable tank / container capacity in liters", CompletionItemKind.PROPERTY, "GameMod"),
      CppCandidate("powerConsumer", "<powerConsumer ptoRpm=\"540\" neededMinPtoPower=\"150\"/>", "Required tractor power consumption parameters", CompletionItemKind.SNIPPET, "GameMod"),
      CppCandidate("motorized.motor", "<motor torqueScale=\"2.0\" minRpm=\"850\" maxRpm=\"2200\" maxForwardSpeed=\"53\" brakeForce=\"15\"/>", "Complete vehicle motor XML configuration", CompletionItemKind.SNIPPET, "GameMod"),
      CppCandidate("fillUnitConfigurations", "<fillUnitConfigurations>\n    <fillUnitConfiguration>\n        <fillUnits>\n            <fillUnit unitText=\"\$l\" fillTypes=\"wheat barley canola corn\" capacity=\"20000\"/>\n        </fillUnits>\n    </fillUnitConfiguration>\n</fillUnitConfigurations>", "Multi-crop fill unit specification template", CompletionItemKind.SNIPPET, "GameMod")
  )

  // 16. Reverse Engineering, Native Hooking & Mod Menu Templates
  private val REVERSE_ENGINEERING_AND_MODDING = listOf(
      CppCandidate(
          label = "floating_mod_menu",
          insertText = """
// Android Floating Mod Menu (ImGui + Native Canvas)
void DrawModMenu() {
    static bool show_menu = true;
    static bool god_mode = false;
    static float speed_multiplier = 1.0f;
    static int player_coins = 99999;

    if (!show_menu) return;

    ImGui::SetNextWindowSize(ImVec2(320, 260), ImGuiCond_FirstUseEver);
    if (ImGui::Begin("ROXUM Mod Menu", &show_menu, ImGuiWindowFlags_NoCollapse)) {
        ImGui::TextColored(ImVec4(0.2f, 0.8f, 1.0f, 1.0f), "⚡ Status: Active & Injected");
        ImGui::Separator();

        if (ImGui::Checkbox("God Mode / Infinite Health", &god_mode)) {
            // Apply memory patch or toggle hook flag
        }

        ImGui::SliderFloat("Speed Multiplier", &speed_multiplier, 1.0f, 10.0f, "%.1fx");
        ImGui::InputInt("Coins Value", &player_coins);

        ImGui::Spacing();
        if (ImGui::Button("Apply Patches", ImVec2(-1, 36))) {
            // Memory write / patch execution
        }
        ImGui::End();
    }
}
""".trimIndent(),
          detail = "Complete ImGui Floating Mod Menu template with toggles, sliders & styling",
          kind = CompletionItemKind.SNIPPET,
          category = "ReverseEngineering"
      ),
      CppCandidate(
          label = "and64_inline_hook",
          insertText = """
#include <And64InlineHook.hpp>

static int (*orig_func)(void* instance, int val);
static int hook_func(void* instance, int val) {
    // Custom pre-execution logic
    return orig_func(instance, val);
}

void setup_and64_hook(void* target_sym) {
    A64HookFunction(target_sym, (void*)hook_func, (void**)&orig_func);
}
""".trimIndent(),
          detail = "And64InlineHook ARM64 native hook template",
          kind = CompletionItemKind.SNIPPET,
          category = "Hooking"
      ),
      CppCandidate(
          label = "shadowhook_hook",
          insertText = """
#include <shadowhook.h>

static void* (*orig_target)(void* a1, int a2);
static void* proxy_target(void* a1, int a2) {
    // Hook implementation
    return orig_target(a1, a2);
}

void install_shadowhook() {
    shadowhook_init(SHADOWHOOK_MODE_UNIQUE, true);
    void* stub = shadowhook_hook_sym_name("libtarget.so", "target_symbol_name", (void*)proxy_target, (void**)&orig_target);
}
""".trimIndent(),
          detail = "ByteDance Shadowhook sym_name hook template",
          kind = CompletionItemKind.SNIPPET,
          category = "Hooking"
      ),
      CppCandidate(
          label = "substrate_hook",
          insertText = """
#include <substrate.h>

static int (*orig_func)(int x);
static int my_func(int x) {
    return orig_func(x);
}

void install_substrate_hook(void* symbol_addr) {
    MSHookFunction(symbol_addr, (void*)my_func, (void**)&orig_func);
}
""".trimIndent(),
          detail = "Substrate MSHookFunction template",
          kind = CompletionItemKind.SNIPPET,
          category = "Hooking"
      ),
      CppCandidate(
          label = "zygisk_module",
          insertText = """
#include <zygisk.hpp>

class RoxumZygiskModule : public zygisk::ModuleBase {
public:
    void onLoad(zygisk::Api* api, JNIEnv* env) override {
        this->api = api;
        this->env = env;
    }
    void preAppSpecialize(zygisk::AppSpecializeArgs* args) override {
        // App pre-specialization inspection
    }
    void postAppSpecialize(const zygisk::AppSpecializeArgs* args) override {
        // App post-specialization hook installation
    }
private:
    zygisk::Api* api = nullptr;
    JNIEnv* env = nullptr;
};

REGISTER_ZYGISK_MODULE(RoxumZygiskModule)
""".trimIndent(),
          detail = "Zygisk native companion module template",
          kind = CompletionItemKind.SNIPPET,
          category = "Zygisk"
      ),
      CppCandidate(
          label = "arm64_patch_nop",
          insertText = "*(uint32_t*)target_addr = 0xD503201F; // NOP instruction in ARM64",
          detail = "ARM64 NOP opcode patch (0xD503201F)",
          kind = CompletionItemKind.SNIPPET,
          category = "ReverseEngineering"
      ),
      CppCandidate(
          label = "arm64_patch_ret_true",
          insertText = """
// Patch function to return true (1) in ARM64: MOV W0, #1 ; RET
uint32_t patch[] = { 0x52800020, 0xD65F03C0 };
KittyMemory::memWrite((void*)target_addr, patch, sizeof(patch));
""".trimIndent(),
          detail = "ARM64 return true (MOV W0, #1 ; RET) patch",
          kind = CompletionItemKind.SNIPPET,
          category = "ReverseEngineering"
      ),
      CppCandidate(
          label = "arm64_patch_ret_false",
          insertText = """
// Patch function to return false (0) in ARM64: MOV W0, #0 ; RET
uint32_t patch[] = { 0x52800000, 0xD65F03C0 };
KittyMemory::memWrite((void*)target_addr, patch, sizeof(patch));
""".trimIndent(),
          detail = "ARM64 return false (MOV W0, #0 ; RET) patch",
          kind = CompletionItemKind.SNIPPET,
          category = "ReverseEngineering"
      ),
      CppCandidate(
          label = "il2cpp_resolve_icall",
          insertText = """
typedef void* (*t_icall)();
t_icall resolve_fn = (t_icall)il2cpp_resolve_icall("Namespace.Class::Method");
if (resolve_fn) {
    resolve_fn();
}
""".trimIndent(),
          detail = "Resolve Unity IL2CPP internal call function pointer",
          kind = CompletionItemKind.SNIPPET,
          category = "IL2CPP"
      ),
      CppCandidate(
          label = "world_to_screen_esp",
          insertText = """
struct Vector3 { float x, y, z; };
struct Vector2 { float x, y; };

bool WorldToScreen(Vector3 pos, Vector2& screen, float matrix[16], int width, int height) {
    float clipCoords[4];
    clipCoords[0] = pos.x * matrix[0] + pos.y * matrix[4] + pos.z * matrix[8] + matrix[12];
    clipCoords[1] = pos.x * matrix[1] + pos.y * matrix[5] + pos.z * matrix[9] + matrix[13];
    clipCoords[2] = pos.x * matrix[2] + pos.y * matrix[6] + pos.z * matrix[10] + matrix[14];
    clipCoords[3] = pos.x * matrix[3] + pos.y * matrix[7] + pos.z * matrix[11] + matrix[15];

    if (clipCoords[3] < 0.1f) return false;

    Vector3 ndc;
    ndc.x = clipCoords[0] / clipCoords[3];
    ndc.y = clipCoords[1] / clipCoords[3];

    screen.x = (width / 2.0f * ndc.x) + (ndc.x + width / 2.0f);
    screen.y = -(height / 2.0f * ndc.y) + (ndc.y + height / 2.0f);
    return true;
}
""".trimIndent(),
          detail = "WorldToScreen 3D to 2D projection calculation for ESP overlays",
          kind = CompletionItemKind.SNIPPET,
          category = "ReverseEngineering"
      ),
      CppCandidate(
          label = "imgui_esp_box",
          insertText = """
void DrawESPBox(float x, float y, float w, float h, ImU32 color) {
    ImDrawList* draw = ImGui::GetBackgroundDrawList();
    // Bounding Box
    draw->AddRect(ImVec2(x, y), ImVec2(x + w, y + h), color, 0.0f, 0, 1.5f);
    // Snapline from top/crosshair
    draw->AddLine(ImVec2(ImGui::GetIO().DisplaySize.x / 2.0f, 0), ImVec2(x + w / 2.0f, y), color, 1.0f);
}
""".trimIndent(),
          detail = "Draw ESP 2D bounding box and snaplines using ImGui DrawList",
          kind = CompletionItemKind.SNIPPET,
          category = "ImGui"
      ),
      CppCandidate(
          label = "bypass_ssl_pinning",
          insertText = """
// OpenSSL / BoringSSL SSL_CTX_set_custom_verify hook template
static void (*orig_SSL_CTX_set_custom_verify)(void* ctx, int mode, void* callback);
static void hook_SSL_CTX_set_custom_verify(void* ctx, int mode, void* callback) {
    // Mode 0 disables verification
    orig_SSL_CTX_set_custom_verify(ctx, 0, nullptr);
}
""".trimIndent(),
          detail = "Native OpenSSL SSL certificate verification bypass hook",
          kind = CompletionItemKind.SNIPPET,
          category = "ReverseEngineering"
      ),
      CppCandidate(
          label = "bypass_root_check",
          insertText = """
#include <dlfcn.h>
#include <unistd.h>
#include <errno.h>

static int (*orig_access)(const char* pathname, int mode);
int hook_access(const char* pathname, int mode) {
    if (pathname && (strstr(pathname, "su") || strstr(pathname, "magisk") || strstr(pathname, "daemonsu"))) {
        errno = ENOENT;
        return -1;
    }
    return orig_access(pathname, mode);
}
""".trimIndent(),
          detail = "Native access hook to hide root/su binaries and bypass root detection",
          kind = CompletionItemKind.SNIPPET,
          category = "ReverseEngineering"
      )
  )

  // 14. Real Human-Written Mod Menu, ImGui, JNI & Memory Snippets from SRC
  private val HUMAN_WRITTEN_MOD_MENU_SRC_SNIPPETS = listOf(
      CppCandidate(
          label = "hookaf_macro",
          insertText = """
#define HOOKAF(ret, func, ...) \
    ret (*orig##func)(__VA_ARGS__); \
    ret my##func(__VA_ARGS__)
""".trimIndent() + "\n",
          detail = "Convenient macro to declare original and replacement hook function prototypes",
          kind = CompletionItemKind.SNIPPET,
          category = "Hooking"
      ),
      CppCandidate(
          label = "dobby_hook_func",
          insertText = "DobbyHook((void*)target_address, (void*)my_func, (void**)&orig_func);",
          detail = "Dobby inline hook function call: DobbyHook(target, replace, backup)",
          kind = CompletionItemKind.FUNCTION,
          category = "Hooking"
      ),
      CppCandidate(
          label = "hook_eglSwapBuffers",
          insertText = """
EGLBoolean (*old_eglSwapBuffers)(EGLDisplay dpy, EGLSurface surface);
EGLBoolean hook_eglSwapBuffers(EGLDisplay dpy, EGLSurface surface) {
    static bool is_setup = false;
    if (!is_setup) {
        SetupImgui();
        is_setup = true;
    }
    ImGui_ImplOpenGL3_NewFrame();
    ImGui::NewFrame();
    DrawESP();
    DrawMenu();
    ImGui::Render();
    ImGui_ImplOpenGL3_RenderDrawData(ImGui::GetDrawData());
    ImGui::EndFrame();
    return old_eglSwapBuffers(dpy, surface);
}
""".trimIndent() + "\n",
          detail = "Complete eglSwapBuffers hook lifecycle for rendering Dear ImGui overlay in Android games",
          kind = CompletionItemKind.SNIPPET,
          category = "ImGui"
      ),
      CppCandidate(
          label = "unity_touch_to_imgui",
          insertText = """
enum TouchPhase { Began = 0, Moved = 1, Stationary = 2, Ended = 3, Canceled = 4 };
struct Vector2_f { float x, y; };
struct Touch_Fields {
    int32_t m_FingerId;
    Vector2_f m_Position;
    Vector2_f m_RawPosition;
    Vector2_f m_PositionDelta;
    float m_TimeDelta;
    int32_t m_TapCount;
    int32_t m_Phase;
};

// Inside eglSwapBuffers hook:
ImGuiIO& io = ImGui::GetIO();
int (*TouchCount)(void*) = (int (*)(void*)) Il2CppGetMethodOffset("UnityEngine.dll", "UnityEngine", "Input", "get_touchCount", 0);
if (TouchCount && TouchCount(nullptr) > 0) {
    Touch_Fields touch = ((Touch_Fields (*)(int)) Il2CppGetMethodOffset("UnityEngine.dll", "UnityEngine", "Input", "GetTouch", 1))(0);
    float reverseY = io.DisplaySize.y - touch.m_Position.y;
    if (touch.m_Phase == Began || touch.m_Phase == Stationary) {
        io.MousePos = ImVec2(touch.m_Position.x, reverseY);
        io.MouseDown[0] = true;
    } else if (touch.m_Phase == Moved) {
        io.MousePos = ImVec2(touch.m_Position.x, reverseY);
    } else if (touch.m_Phase == Ended || touch.m_Phase == Canceled) {
        io.MouseDown[0] = false;
        io.MousePos = ImVec2(-1, -1);
    }
} else {
    io.MouseDown[0] = false;
}
""".trimIndent() + "\n",
          detail = "Convert Unity engine touch events (UnityEngine.Input.GetTouch) to ImGui mouse input",
          kind = CompletionItemKind.SNIPPET,
          category = "Unity"
      ),
      CppCandidate(
          label = "anativewindow_screen_size_hook",
          insertText = """
static int screenWidth = 0;
static int screenHeight = 0;
static int32_t (*orig_ANativeWindow_getWidth)(ANativeWindow* window);
int32_t hook_ANativeWindow_getWidth(ANativeWindow* window) {
    screenWidth = orig_ANativeWindow_getWidth(window);
    return screenWidth;
}
static int32_t (*orig_ANativeWindow_getHeight)(ANativeWindow* window);
int32_t hook_ANativeWindow_getHeight(ANativeWindow* window) {
    screenHeight = orig_ANativeWindow_getHeight(window);
    return screenHeight;
}
""".trimIndent() + "\n",
          detail = "Hook ANativeWindow_getWidth and ANativeWindow_getHeight for dynamic display resolution",
          kind = CompletionItemKind.SNIPPET,
          category = "Hooking"
      ),
      CppCandidate(
          label = "tools_find_pattern",
          insertText = """
#define INRANGE(x, a, b) (x >= a && x <= b)
#define getBits(x) (INRANGE(x,'0','9') ? (x - '0') : ((x&(~0x20)) - 'A' + 0xa))
#define getByte(x) (getBits(x[0]) << 4 | getBits(x[1]))

uintptr_t FindPattern(const char* lib, const char* pattern) {
    uintptr_t start = GetBaseAddress(lib);
    uintptr_t end = GetEndAddress(lib);
    if (!start || !end) return 0;
    auto curPat = reinterpret_cast<const unsigned char*>(pattern);
    uintptr_t firstMatch = 0;
    for (uintptr_t pCur = start; pCur < end; ++pCur) {
        if (*(uint8_t*)curPat == (uint8_t)'?' || *(uint8_t*)pCur == getByte(curPat)) {
            if (!firstMatch) firstMatch = pCur;
            curPat += (*(uint16_t*)curPat == (uint16_t)'??' || *(uint8_t*)curPat != (uint8_t)'?') ? 2 : 1;
            if (!*curPat) return firstMatch;
            curPat++;
            if (!*curPat) return firstMatch;
        } else if (firstMatch) {
            pCur = firstMatch;
            curPat = reinterpret_cast<const unsigned char*>(pattern);
            firstMatch = 0;
        }
    }
    return 0;
}
""".trimIndent() + "\n",
          detail = "Wildcard memory pattern scanner for AArch64 and ARM instructions in game libraries",
          kind = CompletionItemKind.SNIPPET,
          category = "ReverseEngineering"
      ),
      CppCandidate(
          label = "tools_is_ptr_valid",
          insertText = """
bool IsPtrValid(void* addr) {
    if (!addr) return false;
    static int fd = -1;
    if (fd == -1) {
        fd = open("/dev/random", O_WRONLY);
    }
    return write(fd, addr, 4) >= 0;
}
""".trimIndent() + "\n",
          detail = "Safely check if memory address pointer is readable/writable without crashing using /dev/random",
          kind = CompletionItemKind.SNIPPET,
          category = "ReverseEngineering"
      ),
      CppCandidate(
          label = "tools_get_base_address",
          insertText = """
uintptr_t GetBaseAddress(const char* soname) {
    uintptr_t base = 0;
    char line[512];
    FILE* f = fopen("/proc/self/maps", "r");
    if (!f) return 0;
    while (fgets(line, sizeof(line), f)) {
        uintptr_t tmpBase;
        char tmpName[256];
        if (sscanf(line, "%" PRIXPTR "-%*" PRIXPTR " %*s %*s %*s %*s %s", &tmpBase, tmpName) > 0) {
            if (strstr(tmpName, soname)) {
                base = tmpBase;
                break;
            }
        }
    }
    fclose(f);
    return base;
}
""".trimIndent() + "\n",
          detail = "Retrieve module load base address from /proc/self/maps by shared library name",
          kind = CompletionItemKind.SNIPPET,
          category = "ReverseEngineering"
      ),
      CppCandidate(
          label = "imgui_neon_blue_theme",
          insertText = """
void SetNeonBlueTheme() {
    ImGuiStyle* style = &ImGui::GetStyle();
    style->Alpha = 1.0f;
    style->WindowRounding = 10.0f;
    style->WindowTitleAlign = ImVec2(0.5f, 0.5f);
    style->FrameRounding = 10.0f;
    style->FramePadding = ImVec2(4, 7);
    style->ScrollbarSize = 25;

    ImVec4 NeonColor = ImVec4(0.0f, 0.5f, 1.0f, 1.0f);
    ImVec4 bgColor   = ImVec4(0.02f, 0.02f, 0.06f, 1.0f);
    ImVec4 hover     = ImVec4(NeonColor.x, NeonColor.y, NeonColor.z, 0.6f);
    ImVec4 active    = ImVec4(NeonColor.x, NeonColor.y, NeonColor.z, 0.8f);

    style->Colors[ImGuiCol_Text]          = ImVec4(0.9f, 0.9f, 1.0f, 1.0f);
    style->Colors[ImGuiCol_WindowBg]      = bgColor;
    style->Colors[ImGuiCol_ChildBg]       = ImVec4(0.04f, 0.04f, 0.10f, 0.9f);
    style->Colors[ImGuiCol_Border]        = ImVec4(NeonColor.x * 0.3f, NeonColor.y * 0.3f, NeonColor.z * 0.3f, 1.0f);
    style->Colors[ImGuiCol_FrameBg]       = ImVec4(0.1f, 0.2f, 0.3f, 0.6f);
    style->Colors[ImGuiCol_FrameBgHovered]= hover;
    style->Colors[ImGuiCol_FrameBgActive] = active;
    style->Colors[ImGuiCol_TitleBg]       = ImVec4(0.02f, 0.05f, 0.10f, 1.0f);
    style->Colors[ImGuiCol_TitleBgActive] = ImVec4(0.05f, 0.10f, 0.20f, 1.0f);
    style->Colors[ImGuiCol_CheckMark]     = active;
    style->Colors[ImGuiCol_SliderGrab]    = hover;
}
""".trimIndent() + "\n",
          detail = "Neon Blue Cyberpunk visual style theme configuration for Dear ImGui mod menus",
          kind = CompletionItemKind.SNIPPET,
          category = "ImGui"
      ),
      CppCandidate(
          label = "zygisk_module_template",
          insertText = """
#include "zygisk.hpp"
#include <thread>
#include <jni.h>

using zygisk::Api;
using zygisk::AppSpecializeArgs;

class MyZygiskModule : public zygisk::ModuleBase {
public:
    void onLoad(Api* api, JNIEnv* env) override {
        this->api_ = api;
        this->env_ = env;
    }
    void preAppSpecialize(AppSpecializeArgs* args) override {
        const char* proc = env_->GetStringUTFChars(args->nice_name, nullptr);
        is_game_ = (proc && strcmp(proc, "com.target.game") == 0);
        env_->ReleaseStringUTFChars(args->nice_name, proc);
    }
    void postAppSpecialize(const AppSpecializeArgs* args) override {
        if (is_game_) {
            std::thread{[]() {
                // Initialize hacks / hooks
            }}.detach();
        }
    }
private:
    Api* api_ = nullptr;
    JNIEnv* env_ = nullptr;
    bool is_game_ = false;
};

REGISTER_ZYGISK_MODULE(MyZygiskModule)
""".trimIndent() + "\n",
          detail = "Complete Zygisk module template with app specialization and background thread startup",
          kind = CompletionItemKind.SNIPPET,
          category = "Hooking"
      ),
      CppCandidate(
          label = "process_vm_readv_syscall",
          insertText = """
#include <sys/uio.h>
#include <unistd.h>
#include <sys/syscall.h>

#if defined(__aarch64__)
#define process_vm_readv_syscall 270
#define process_vm_writev_syscall 271
#elif defined(__arm__)
#define process_vm_readv_syscall 376
#define process_vm_writev_syscall 377
#endif

bool pvm_read(void* address, void* buffer, size_t size) {
    struct iovec local = { buffer, size };
    struct iovec remote = { address, size };
    return syscall(process_vm_readv_syscall, getpid(), &local, 1, &remote, 1, 0) == size;
}

bool pvm_write(void* address, void* buffer, size_t size) {
    struct iovec local = { buffer, size };
    struct iovec remote = { address, size };
    return syscall(process_vm_writev_syscall, getpid(), &local, 1, &remote, 1, 0) == size;
}
""".trimIndent() + "\n",
          detail = "Direct kernel syscall wrappers for process_vm_readv and process_vm_writev",
          kind = CompletionItemKind.SNIPPET,
          category = "ReverseEngineering"
      ),
      CppCandidate(
          label = "imgui_menu_window",
          insertText = """
ImGui::SetNextWindowSize(ImVec2(650, 480), ImGuiCond_FirstUseEver);
if (ImGui::Begin("ROXUM Mod Menu", nullptr, ImGuiWindowFlags_NoCollapse)) {
    ImGui::SeparatorText("Features");
    static bool esp_enabled = false;
    ImGui::Checkbox("Enable ESP", &esp_enabled);
    static float esp_dist = 100.0f;
    ImGui::SliderFloat("Max Distance", &esp_dist, 10.0f, 500.0f);
    if (ImGui::Button("Reset All", ImVec2(ImGui::GetContentRegionAvail().x, 0))) {
        esp_enabled = false;
    }
    ImGui::End();
}
""".trimIndent() + "\n",
          detail = "Complete Dear ImGui mod menu window template with controls and responsive sizing",
          kind = CompletionItemKind.SNIPPET,
          category = "ImGui"
      )
  )

  val ALL_CATALOGS = C_STANDARD + CPP_STL + NDK_CORE + JNI_CATALOG + NATIVE_HOOKING +
      UNREAL_UE4SS + UNITY_IL2CPP + DEAR_IMGUI + OPENGL_GLES + EGL_CATALOG + VULKAN_GLM + TEMPLATES +
      KITTY_MEMORY + FRIDA_SNIPPETS + GAME_MODDING_TEMPLATES + REVERSE_ENGINEERING_AND_MODDING +
      HUMAN_WRITTEN_MOD_MENU_SRC_SNIPPETS

  fun complete(
      content: ContentReference,
      position: CharPosition,
      publisher: CompletionPublisher,
      extraArguments: Bundle,
      languageServer: ILanguageServer? = null
  ) {
    publisher.setUpdateThreshold(0)

    val currentLine = content.getLine(position.line)
    val lineToCursor = currentLine.subSequence(0, position.column).toString()

    val filePath = extraArguments.getString("file", null)
    val seenLabels = HashSet<String>(128)
    for (kwItem in LanguageIntelliSenseBooster.completeCpp(content, position)) {
      if (seenLabels.add(kwItem.ideLabel)) {
        publisher.addItem(kwItem)
      }
    }
    val modderItems = NativeModderCompletionProvider.completeCpp(content, position, filePath)
    for (mItem in modderItems) {
      if (seenLabels.add(mItem.ideLabel)) {
        publisher.addItem(mItem)
      }
    }

    val prefix = CompletionHelper.computePrefix(content, position) { c ->
      c.isLetterOrDigit() || c == '_' || c == ':' || c == '#' || c == '<' || c == '>' || c == '~' || c == '.'
    }

    if (prefix.isBlank() && !lineToCursor.endsWith("->") && !lineToCursor.endsWith("::") && !lineToCursor.endsWith(".") && !lineToCursor.trimStart().startsWith("#")) {
      return
    }

    val lowerPrefix = prefix.lowercase(Locale.ROOT)
    val isArrowAccess = lineToCursor.endsWith("->")
    val isScopeAccess = lineToCursor.endsWith("::")
    val isIncludeContext = lineToCursor.trimStart().startsWith("#include")

    val matchedItems = mutableListOf<CompletionItem>()

    for (candidate in ALL_CATALOGS) {
      if (candidate.label in seenLabels) continue
      val lowerLabel = candidate.label.lowercase(Locale.ROOT)
      val lowerInsert = candidate.insertText.lowercase(Locale.ROOT)
      val lastPart = candidate.label.substringAfterLast("::").substringAfterLast(".").lowercase(Locale.ROOT)

      var priority = 3
      var matches = false

      if (isIncludeContext && candidate.label.startsWith("#include")) {
        matches = true
        priority = 0
      } else if (isArrowAccess && (candidate.label.contains("->") || candidate.category == "JNI")) {
        matches = true
        priority = 0
      } else if (isScopeAccess && candidate.label.contains("::")) {
        val scopePrefix = lineToCursor.trimEnd().substringAfterLast(' ', "").substringBeforeLast("::", "")
        if (scopePrefix.isEmpty() || candidate.label.startsWith(scopePrefix, ignoreCase = true)) {
          matches = true
          priority = 0
        }
      } else if (lowerPrefix.isNotEmpty()) {
        if (lowerLabel.startsWith(lowerPrefix)) {
          matches = true
          priority = 0
        } else if (lastPart.startsWith(lowerPrefix)) {
          matches = true
          priority = 1
        } else if (lowerLabel.contains(lowerPrefix)) {
          matches = true
          priority = 2
        } else if (candidate.category.contains(lowerPrefix, ignoreCase = true)) {
          matches = true
          priority = 2
        } else if (candidate.detail.contains(lowerPrefix, ignoreCase = true)) {
          matches = true
          priority = 2
        }
      }

      if (matches) {
        val badgeTag = when (candidate.category.uppercase(Locale.ROOT)) {
          "IMGUI", "DRAWLIST" -> "IMGUI"
          "JNI" -> "JNI"
          "HOOK", "KITTY", "FRIDA", "MOD" -> "HOOK"
          "EGL", "GL", "OPENGL", "VULKAN" -> "GL"
          "NDK" -> "NDK"
          "MACRO" -> "MAC"
          else -> if (candidate.kind == CompletionItemKind.SNIPPET) "SNIP" else "FN"
        }
        val item = CompletionItem().apply {
          ideLabel = candidate.label
          detail = "[$badgeTag] ${candidate.detail}"
          overrideTypeText = candidate.category
          insertText = candidate.insertText
          ideSortText = "1_${priority}_${candidate.label}"
          insertTextFormat = if (candidate.kind == CompletionItemKind.SNIPPET) InsertTextFormat.SNIPPET else InsertTextFormat.PLAIN_TEXT
          completionKind = candidate.kind
          matchLevel = if (priority == 0) CompletionItem.matchLevel(candidate.label, prefix) else com.tom.rv2ide.lsp.models.MatchLevel.PARTIAL_MATCH
          editHandler = CppEditHandler(candidate.label, candidate.insertText)
        }
        matchedItems.add(item)
      }
    }

    // Sort by priority and match level
    matchedItems.sortBy { it.ideSortText }

    for (item in matchedItems.take(50)) {
      if (seenLabels.add(item.ideLabel)) {
        publisher.addItem(item)
      }
    }

    // If LSP Language Server (clangd) is active, query semantic completions
    if (languageServer != null) {
      try {
        if (filePath != null) {
          val cancelChecker = CompletionCancelChecker(publisher)
          val lspProvider = CommonCompletionProvider(languageServer, cancelChecker)
          val lspItems = lspProvider.complete(content, Paths.get(filePath), position) { c ->
            c.isLetterOrDigit() || c == '_' || c == ':' || c == '#' || c == '.' || c == '>'
          }
          for (lspItem in lspItems) {
            if (seenLabels.add(lspItem.ideLabel.trim())) {
              lspItem.editHandler = CppEditHandler(lspItem.ideLabel, lspItem.insertText)
              publisher.addItem(lspItem)
            }
          }
        }
      } catch (_: Throwable) {}
    }
  }
}
