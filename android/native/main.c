/*
 * libmain.so — Android entry point for Sonic 2 HD.
 *
 * SDLActivity loads libSDL2.so, then this library, on the SDL thread it calls
 * the exported SDL_main(). This host then:
 *   1. resolves the app's internal/external storage paths through the
 *      SDLActivity instance (SDL_AndroidGetActivity),
 *   2. preloads the Mono runtime native libraries from the APK lib directory,
 *   3. initialises an embedded Mono VM (net10.0, android-arm64) with the
 *      managed assemblies copied to <files>/managed by MainActivity,
 *   4. invokes S2HD.Program.Main(string[]) — the original game entry point.
 *
 * The game itself (SDL window/OpenGL ES, SDL audio, SDL input + touch) runs
 * entirely in managed code after this handoff.
 */
#include <jni.h>
#include <SDL.h>

#include <android/log.h>
#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define LOG_TAG "S2HD-Native"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static JavaVM *g_vm = NULL;

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    g_vm = vm;
    return JNI_VERSION_1_6;
}

/* --- Minimal Mono embedding API (resolved at runtime with dlsym) --- */
typedef struct _MonoDomain MonoDomain;
typedef struct _MonoAssembly MonoAssembly;
typedef struct _MonoImage MonoImage;
typedef struct _MonoClass MonoClass;
typedef struct _MonoMethod MonoMethod;
typedef struct _MonoObject MonoObject;
typedef struct _MonoString MonoString;
typedef struct _MonoArray MonoArray;

typedef MonoDomain *(*mono_jit_init_fn)(const char *);
typedef void (*mono_set_assemblies_path_fn)(const char *);
typedef MonoAssembly *(*mono_domain_assembly_open_fn)(MonoDomain *, const char *);
typedef MonoImage *(*mono_assembly_get_image_fn)(MonoAssembly *);
typedef MonoClass *(*mono_class_from_name_fn)(MonoImage *, const char *, const char *);
typedef MonoMethod *(*mono_class_get_method_from_name_fn)(MonoClass *, const char *, int);
typedef MonoObject *(*mono_runtime_invoke_fn)(MonoMethod *, MonoObject *, void **, MonoObject **);
typedef MonoString *(*mono_string_new_fn)(MonoDomain *, const char *);
typedef MonoArray *(*mono_array_new_fn)(MonoDomain *, MonoClass *, uintptr_t);
typedef void (*mono_array_setref_fn)(MonoArray *, uintptr_t, MonoObject *);
typedef MonoClass *(*mono_get_string_class_fn)(void);
typedef void (*mono_install_exception_delegate_fn)(void *);
typedef void (*mono_jit_cleanup_fn)(MonoDomain *);
typedef char *(*mono_object_to_string_fn)(MonoObject *, char **);

static void *must_sym(void *handle, const char *name) {
    void *p = dlsym(handle, name);
    if (!p) LOGE("Missing Mono symbol %s: %s", name, dlerror());
    return p;
}

static char *call_string_method(JNIEnv *env, jobject obj, const char *method) {
    if (obj == NULL) return NULL;
    jclass cls = (*env)->GetObjectClass(env, obj);
    if (cls == NULL) return NULL;
    jmethodID mid = (*env)->GetMethodID(env, cls, method, "()Ljava/lang/String;");
    if (mid == NULL) {
        (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, cls);
        return NULL;
    }
    jstring js = (jstring)(*env)->CallObjectMethod(env, obj, mid);
    (*env)->DeleteLocalRef(env, cls);
    if (js == NULL) {
        (*env)->ExceptionClear(env);
        return NULL;
    }
    const char *utf = (*env)->GetStringUTFChars(env, js, NULL);
    char *copy = utf ? strdup(utf) : NULL;
    if (utf) (*env)->ReleaseStringUTFChars(env, js, utf);
    (*env)->DeleteLocalRef(env, js);
    return copy;
}

static char *activity_files_dir(JNIEnv *env, jobject activity) {
    jclass cls = (*env)->GetObjectClass(env, activity);
    jmethodID mid = (*env)->GetMethodID(env, cls, "getFilesDir", "()Ljava/io/File;");
    (*env)->DeleteLocalRef(env, cls);
    if (!mid) { (*env)->ExceptionClear(env); return NULL; }
    jobject file = (*env)->CallObjectMethod(env, activity, mid);
    if (!file) { (*env)->ExceptionClear(env); return NULL; }
    char *path = call_string_method(env, file, "getAbsolutePath");
    (*env)->DeleteLocalRef(env, file);
    return path;
}

static char *activity_native_lib_dir(JNIEnv *env, jobject activity) {
    jclass cls = (*env)->GetObjectClass(env, activity);
    jmethodID mid = (*env)->GetMethodID(env, cls, "getApplicationInfo", "()Landroid/content/pm/ApplicationInfo;");
    (*env)->DeleteLocalRef(env, cls);
    if (!mid) { (*env)->ExceptionClear(env); return NULL; }
    jobject info = (*env)->CallObjectMethod(env, activity, mid);
    if (!info) { (*env)->ExceptionClear(env); return NULL; }
    jclass icls = (*env)->GetObjectClass(env, info);
    jfieldID fid = (*env)->GetFieldID(env, icls, "nativeLibraryDir", "Ljava/lang/String;");
    char *path = NULL;
    if (fid) {
        jstring js = (jstring)(*env)->GetObjectField(env, info, fid);
        if (js) {
            const char *utf = (*env)->GetStringUTFChars(env, js, NULL);
            if (utf) { path = strdup(utf); (*env)->ReleaseStringUTFChars(env, js, utf); }
            (*env)->DeleteLocalRef(env, js);
        }
    }
    (*env)->DeleteLocalRef(env, icls);
    (*env)->DeleteLocalRef(env, info);
    return path;
}

static void preload_native_lib(const char *dir, const char *filename) {
    char path[1024];
    snprintf(path, sizeof(path), "%s/%s", dir, filename);
    void *h = dlopen(path, RTLD_NOW | RTLD_GLOBAL);
    if (!h) LOGE("dlopen %s failed: %s", path, dlerror());
    else LOGI("Preloaded %s", filename);
}

int SDL_main(int argc, char **argv) {
    (void)argc;
    (void)argv;
    LOGI("SDL_main entered (pid=%d)", getpid());

    JNIEnv *env = (JNIEnv *)SDL_AndroidGetJNIEnv();
    jobject activity = (jobject)SDL_AndroidGetActivity();
    if (env == NULL || activity == NULL) {
        LOGE("SDL_AndroidGetJNIEnv/Activity returned NULL");
        return 1;
    }

    char *filesDir = activity_files_dir(env, activity);
    char *libDir = activity_native_lib_dir(env, activity);
    const char *internalPath = SDL_AndroidGetInternalStoragePath();
    const char *externalPath = SDL_AndroidGetExternalStoragePath();
    LOGI("filesDir=%s libDir=%s internal=%s external=%s",
         filesDir ? filesDir : "(null)", libDir ? libDir : "(null)",
         internalPath ? internalPath : "(null)", externalPath ? externalPath : "(null)");

    char managedDir[1024];
    if (filesDir) snprintf(managedDir, sizeof(managedDir), "%s/managed", filesDir);
    else snprintf(managedDir, sizeof(managedDir), "%s/managed", internalPath ? internalPath : "/data/data/com.sonicorca.s2hd/files");

    char dataDir[1024] = "";
    if (externalPath && externalPath[0]) snprintf(dataDir, sizeof(dataDir), "%s/S2HD", externalPath);
    else snprintf(dataDir, sizeof(dataDir), "/sdcard/Android/data/com.sonicorca.s2hd/files/S2HD");
    setenv("S2HD_DATA_DIR", dataDir, 1);

    void *mono = NULL;
    const char *monoCandidates[] = {"libmonosgen-2.0.so", "libmonodroid.so", NULL};
    if (libDir) {
        for (int i = 0; monoCandidates[i] && !mono; i++) {
            char p[1024];
            snprintf(p, sizeof(p), "%s/%s", libDir, monoCandidates[i]);
            mono = dlopen(p, RTLD_NOW | RTLD_GLOBAL);
            if (!mono) LOGE("dlopen %s: %s", p, dlerror());
        }
        /* Mono P/Invokes its System.*.Native helpers + components by name. */
        preload_native_lib(libDir, "libSystem.Native.so");
        preload_native_lib(libDir, "libSystem.Globalization.Native.so");
        preload_native_lib(libDir, "libSystem.IO.Compression.Native.so");
        preload_native_lib(libDir, "libSystem.Security.Cryptography.Native.Android.so");
        preload_native_lib(libDir, "libmono-component-debugger.so");
        preload_native_lib(libDir, "libmono-component-diagnostics_tracing.so");
        preload_native_lib(libDir, "libmono-component-hot_reload.so");
        preload_native_lib(libDir, "libmono-component-marshal-ilgen.so");
    }
    if (!mono) mono = dlopen("libmonosgen-2.0.so", RTLD_NOW | RTLD_GLOBAL);
    if (!mono) {
        LOGE("Failed to load Mono runtime: %s", dlerror());
        return 1;
    }

    mono_set_assemblies_path_fn set_paths = (mono_set_assemblies_path_fn)must_sym(mono, "mono_set_assemblies_path");
    mono_jit_init_fn jit_init = (mono_jit_init_fn)must_sym(mono, "mono_jit_init");
    if (!set_paths || !jit_init) return 1;

    setenv("MONO_PATH", managedDir, 1);
    set_paths(managedDir);

    MonoDomain *domain = jit_init("S2HD");
    if (!domain) {
        LOGE("mono_jit_init failed");
        return 1;
    }
    LOGI("Mono domain initialised, assemblies: %s", managedDir);

    char assemblyPath[1024];
    snprintf(assemblyPath, sizeof(assemblyPath), "%s/S2HD.dll", managedDir);

    mono_domain_assembly_open_fn open_asm = (mono_domain_assembly_open_fn)must_sym(mono, "mono_domain_assembly_open");
    mono_assembly_get_image_fn get_image = (mono_assembly_get_image_fn)must_sym(mono, "mono_assembly_get_image");
    mono_class_from_name_fn class_from_name = (mono_class_from_name_fn)must_sym(mono, "mono_class_from_name");
    mono_class_get_method_from_name_fn get_method = (mono_class_get_method_from_name_fn)must_sym(mono, "mono_class_get_method_from_name");
    mono_runtime_invoke_fn invoke = (mono_runtime_invoke_fn)must_sym(mono, "mono_runtime_invoke");
    mono_string_new_fn string_new = (mono_string_new_fn)must_sym(mono, "mono_string_new");
    mono_array_new_fn array_new = (mono_array_new_fn)must_sym(mono, "mono_array_new");
    mono_array_setref_fn array_setref = (mono_array_setref_fn)must_sym(mono, "mono_array_setref");
    mono_get_string_class_fn get_string_class = (mono_get_string_class_fn)must_sym(mono, "mono_get_string_class");
    mono_jit_cleanup_fn jit_cleanup = (mono_jit_cleanup_fn)dlsym(mono, "mono_jit_cleanup");
    if (!open_asm || !get_image || !class_from_name || !get_method || !invoke || !string_new || !array_new || !array_setref || !get_string_class) {
        LOGE("Missing Mono embedding symbols");
        return 1;
    }

    MonoAssembly *assembly = open_asm(domain, assemblyPath);
    if (!assembly) {
        LOGE("mono_domain_assembly_open failed for %s", assemblyPath);
        return 1;
    }
    MonoImage *image = get_image(assembly);
    MonoClass *programClass = class_from_name(image, "S2HD", "Program");
    if (!programClass) {
        LOGE("S2HD.Program class not found");
        return 1;
    }
    MonoMethod *mainMethod = get_method(programClass, "Main", 1);
    if (!mainMethod) {
        LOGE("S2HD.Program.Main(string[]) not found");
        return 1;
    }

    MonoClass *stringClass = get_string_class();
    MonoArray *argsArray = array_new(domain, stringClass, 0);
    void *invokeArgs[1] = {argsArray};
    MonoObject *exception = NULL;
    LOGI("Invoking S2HD.Program.Main");
    invoke(mainMethod, NULL, invokeArgs, &exception);
    if (exception) {
        mono_object_to_string_fn obj_to_string = (mono_object_to_string_fn)dlsym(mono, "mono_object_to_string");
        if (obj_to_string) {
            char *excMsg = NULL;
            MonoString *s = (MonoString *)obj_to_string(exception, &excMsg);
            (void)s;
            LOGE("Managed exception: %s", excMsg ? excMsg : "(unknown)");
        } else {
            LOGE("Managed exception thrown (no mono_object_to_string)");
        }
        if (jit_cleanup) jit_cleanup(domain);
        return 1;
    }
    LOGI("Managed game loop exited cleanly");
    if (jit_cleanup) jit_cleanup(domain);
    /* Exit the process so a relaunch gets a fresh Mono VM (re-init in the
       same process is unsupported); SDLActivity treats this as app quit. */
    _exit(0);
    return 0;
}
