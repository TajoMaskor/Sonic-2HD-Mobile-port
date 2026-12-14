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
/* Kept for errors raised later from managed code (same SDL thread). */
static JNIEnv *g_env = NULL;
static jobject g_activity = NULL;
static int g_fatal_shown = 0;

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    g_vm = vm;
    return JNI_VERSION_1_6;
}

/*
 * Ask the activity to show a fatal-error dialog (MainActivity.showFatalError)
 * on the UI thread. Returns 1 when the call was made successfully.
 */
static int show_fatal(JNIEnv *env, jobject activity, const char *title, const char *message) {
    LOGE("FATAL: %s: %s", title, message);
    if (!env || !activity) return 0;
    jclass cls = (*env)->GetObjectClass(env, activity);
    if (!cls) return 0;
    jmethodID mid = (*env)->GetMethodID(env, cls, "showFatalError", "(Ljava/lang/String;Ljava/lang/String;)V");
    if (!mid) {
        LOGE("MainActivity.showFatalError(String,String) not found");
        (*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, cls);
        return 0;
    }
    jstring jtitle = (*env)->NewStringUTF(env, title ? title : "Sonic 2 HD");
    jstring jmsg = (*env)->NewStringUTF(env, message ? message : "(no details)");
    (*env)->CallVoidMethod(env, activity, mid, jtitle, jmsg);
    int ok = !(*env)->ExceptionCheck(env);
    if (!ok) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
    }
    if (jtitle) (*env)->DeleteLocalRef(env, jtitle);
    if (jmsg) (*env)->DeleteLocalRef(env, jmsg);
    (*env)->DeleteLocalRef(env, cls);
    g_fatal_shown = ok;
    return ok;
}

/* Show the error dialog and keep the process (and the dialog) alive; the
 * dialog's Exit button terminates the app. Returns only if no dialog could
 * be shown, so the caller can then exit normally. */
static int fatal(JNIEnv *env, jobject activity, const char *title, const char *message) {
    if (show_fatal(env, activity, title, message)) {
        for (;;) pause();
    }
    return 1;
}

/* Called from managed code (DllImport "main") for unrecoverable errors. */
__attribute__((visibility("default")))
void s2hd_show_fatal_message(const char *title, const char *message) {
    fatal(g_env, g_activity, title, message);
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
typedef MonoClass *(*mono_get_string_class_fn)(void);
typedef void (*mono_jit_cleanup_fn)(MonoDomain *);
typedef MonoString *(*mono_object_to_string_fn)(MonoObject *, MonoObject **);
typedef char *(*mono_string_to_utf8_fn)(MonoString *);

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
    g_env = env;
    g_activity = (*env)->NewGlobalRef(env, activity);
    LOGI("JNI env/activity acquired");

    char *filesDir = activity_files_dir(env, activity);
    char *libDir = activity_native_lib_dir(env, activity);
    const char *internalPath = SDL_AndroidGetInternalStoragePath();
    const char *externalPath = SDL_AndroidGetExternalStoragePath();
    LOGI("filesDir=%s libDir=%s internal=%s external=%s",
         filesDir ? filesDir : "(null)", libDir ? libDir : "(null)",
         internalPath ? internalPath : "(null)", externalPath ? externalPath : "(null)");

    /* Context.getFilesDir(): internal storage used by the managed save manager. */
    if (filesDir) setenv("S2HD_FILES_DIR", filesDir, 1);

    char managedDir[1024];
    if (filesDir) snprintf(managedDir, sizeof(managedDir), "%s/managed", filesDir);
    else snprintf(managedDir, sizeof(managedDir), "%s/managed", internalPath ? internalPath : "/data/data/com.sonicorca.s2hd/files");

    char dataDir[1024] = "";
    if (externalPath && externalPath[0]) snprintf(dataDir, sizeof(dataDir), "%s/S2HD", externalPath);
    else snprintf(dataDir, sizeof(dataDir), "%s/S2HD", internalPath ? internalPath : ".");
    setenv("S2HD_DATA_DIR", dataDir, 1);
    LOGI("S2HD_DATA_DIR=%s (put the original S2HD data/*.dat + shaders/*.shader there)", dataDir);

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
        char msg[1024];
        snprintf(msg, sizeof(msg), "Could not load the Mono runtime (libmonosgen-2.0.so): %s", dlerror());
        return fatal(env, activity, "Sonic 2 HD - startup error", msg);
    }

    mono_set_assemblies_path_fn set_paths = (mono_set_assemblies_path_fn)must_sym(mono, "mono_set_assemblies_path");
    mono_jit_init_fn jit_init = (mono_jit_init_fn)must_sym(mono, "mono_jit_init");
    if (!set_paths || !jit_init)
        return fatal(env, activity, "Sonic 2 HD - startup error",
                     "The Mono runtime is missing required entry points (mono_set_assemblies_path/mono_jit_init). See logcat tag S2HD-Native.");

    setenv("MONO_PATH", managedDir, 1);
    set_paths(managedDir);

    LOGI("Initialising Mono domain (assemblies: %s)", managedDir);
    MonoDomain *domain = jit_init("S2HD");
    if (!domain) {
        return fatal(env, activity, "Sonic 2 HD - startup error",
                     "The Mono runtime failed to initialise (mono_jit_init returned NULL). See logcat tag S2HD-Native.");
    }
    LOGI("Mono domain initialised");

    char assemblyPath[1024];
    snprintf(assemblyPath, sizeof(assemblyPath), "%s/S2HD.dll", managedDir);

    mono_domain_assembly_open_fn open_asm = (mono_domain_assembly_open_fn)must_sym(mono, "mono_domain_assembly_open");
    mono_assembly_get_image_fn get_image = (mono_assembly_get_image_fn)must_sym(mono, "mono_assembly_get_image");
    mono_class_from_name_fn class_from_name = (mono_class_from_name_fn)must_sym(mono, "mono_class_from_name");
    mono_class_get_method_from_name_fn get_method = (mono_class_get_method_from_name_fn)must_sym(mono, "mono_class_get_method_from_name");
    mono_runtime_invoke_fn invoke = (mono_runtime_invoke_fn)must_sym(mono, "mono_runtime_invoke");
    mono_string_new_fn string_new = (mono_string_new_fn)must_sym(mono, "mono_string_new");
    mono_array_new_fn array_new = (mono_array_new_fn)must_sym(mono, "mono_array_new");
    /* NOTE: mono_array_setref is intentionally not required: it does not
     * exist in the .NET 10 Mono runtime and the args array is empty anyway.
     * Requiring it made SDL_main exit before Program.Main ever ran. */
    mono_get_string_class_fn get_string_class = (mono_get_string_class_fn)must_sym(mono, "mono_get_string_class");
    mono_jit_cleanup_fn jit_cleanup = (mono_jit_cleanup_fn)dlsym(mono, "mono_jit_cleanup");
    if (!open_asm || !get_image || !class_from_name || !get_method || !invoke || !string_new || !array_new || !get_string_class) {
        return fatal(env, activity, "Sonic 2 HD - startup error",
                     "The Mono runtime is missing required embedding symbols. See logcat tag S2HD-Native.");
    }

    MonoAssembly *assembly = open_asm(domain, assemblyPath);
    if (!assembly) {
        char msg[1200];
        snprintf(msg, sizeof(msg), "Could not open the game assembly:\n%s\n\nReinstall the app (the managed assemblies are copied from the APK on first launch).", assemblyPath);
        return fatal(env, activity, "Sonic 2 HD - startup error", msg);
    }
    MonoImage *image = get_image(assembly);
    MonoClass *programClass = class_from_name(image, "S2HD", "Program");
    if (!programClass) {
        return fatal(env, activity, "Sonic 2 HD - startup error",
                     "S2HD.Program was not found in S2HD.dll. The APK may be corrupted; reinstall it.");
    }
    MonoMethod *mainMethod = get_method(programClass, "Main", 1);
    if (!mainMethod) {
        return fatal(env, activity, "Sonic 2 HD - startup error",
                     "S2HD.Program.Main(string[]) was not found in S2HD.dll. The APK may be corrupted; reinstall it.");
    }

    MonoClass *stringClass = get_string_class();
    MonoArray *argsArray = array_new(domain, stringClass, 0);
    void *invokeArgs[1] = {argsArray};
    MonoObject *exception = NULL;
    LOGI("Invoking S2HD.Program.Main");
    invoke(mainMethod, NULL, invokeArgs, &exception);
    if (exception) {
        mono_object_to_string_fn obj_to_string = (mono_object_to_string_fn)dlsym(mono, "mono_object_to_string");
        mono_string_to_utf8_fn string_to_utf8 = (mono_string_to_utf8_fn)dlsym(mono, "mono_string_to_utf8");
        char *excMsg = NULL;
        if (obj_to_string && string_to_utf8) {
            MonoObject *toStringExc = NULL;
            MonoString *s = obj_to_string(exception, &toStringExc);
            if (s) excMsg = string_to_utf8(s);
        }
        LOGE("Managed exception: %s", excMsg ? excMsg : "(no message)");
        char msg[1400];
        snprintf(msg, sizeof(msg),
                 "The game stopped with an error:\n\n%s\n\nSee logcat tag S2HD for details.",
                 excMsg ? excMsg : "unhandled managed exception");
        /* Do not clean up the Mono domain here: the managed thread is still
         * unwinding and fatal() keeps the process alive for the dialog. */
        return fatal(env, activity, "Sonic 2 HD - error", msg);
    }
    LOGI("Managed game loop exited cleanly");
    if (jit_cleanup) jit_cleanup(domain);
    /* Exit the process so a relaunch gets a fresh Mono VM (re-init in the
       same process is unsupported); SDLActivity treats this as app quit. */
    _exit(0);
    return 0;
}
