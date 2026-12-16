// ANGLE-backed EGL and GLES for Android ELF code on macOS.
#include "elfloader.h"

#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef void *Display;
typedef void *Config;
typedef void *Surface;
typedef int32_t EglInt;
typedef uint32_t EglBool;

enum {
  EGL_NONE = 0x3038, EGL_SURFACE_TYPE = 0x3033, EGL_WINDOW_BIT = 0x4,
  EGL_PBUFFER_BIT = 0x1, EGL_RECORDABLE_ANDROID = 0x3142,
  EGL_WIDTH = 0x3057, EGL_HEIGHT = 0x3056,
  EGL_READ = 0x305A, EGL_CONTEXT_CLIENT_VERSION = 0x3098,
  GL_RGBA = 0x1908, GL_UNSIGNED_BYTE = 0x1401, GL_PACK_ALIGNMENT = 0x0D05,
  GL_PACK_ROW_LENGTH = 0x0D02, GL_PACK_SKIP_ROWS = 0x0D03, GL_PACK_SKIP_PIXELS = 0x0D04,
  GL_PIXEL_PACK_BUFFER = 0x88EB, GL_PIXEL_PACK_BUFFER_BINDING = 0x88ED,
  GL_FRAMEBUFFER = 0x8D40, GL_FRAMEBUFFER_BINDING = 0x8CA6,
  GL_READ_FRAMEBUFFER = 0x8CA8, GL_READ_FRAMEBUFFER_BINDING = 0x8CAA,
  WINDOW_FORMAT_RGBA_8888 = 1,
};

typedef struct {
  jobject surface;
  atomic_uint refs;
  int width, height;
} Window;

typedef struct Output {
  Surface surface;
  Window *window;
  struct Output *next;
} Output;

static void *egl, *gles;
static void *(*angle_proc)(const char *);
static EglBool (*angle_choose)(Display, const EglInt *, Config *, EglInt, EglInt *);
static Surface (*angle_pbuffer)(Display, Config, const EglInt *);
static EglBool (*angle_swap)(Display, Surface);
static EglBool (*angle_destroy)(Display, Surface);
static void *(*angle_current_context)(void);
static Surface (*angle_current_surface)(EglInt);
static EglBool (*angle_query_context)(Display, void *, EglInt, EglInt *);
static void (*get_int)(unsigned, int *);
static void (*pixel_store)(unsigned, int);
static void (*bind_buffer)(unsigned, unsigned);
static void (*bind_framebuffer)(unsigned, unsigned);
static void (*read_pixels)(int, int, int, int, unsigned, unsigned, void *);
static pthread_once_t angle_once = PTHREAD_ONCE_INIT;
static pthread_mutex_t outputs_lock = PTHREAD_MUTEX_INITIALIZER;
static Output *outputs;

static JavaVM *vm;
static jclass helper;
static jmethodID size_method, present_method;
static pthread_key_t attached_key;
static pthread_once_t attached_once = PTHREAD_ONCE_INIT;

static void load_angle(void) {
  const char *dir = getenv("APKSIM_GLES_DIR");
  if (!dir || !*dir) return;
  char path[4096];
  if (snprintf(path, sizeof path, "%s/libEGL.dylib", dir) >= (int)sizeof path) return;
  egl = dlopen(path, RTLD_NOW | RTLD_LOCAL | RTLD_FIRST);
  if (snprintf(path, sizeof path, "%s/libGLESv2.dylib", dir) >= (int)sizeof path) return;
  gles = dlopen(path, RTLD_NOW | RTLD_LOCAL | RTLD_FIRST);
  if (!egl || !gles) return;
  angle_proc = dlsym(egl, "eglGetProcAddress");
  angle_choose = dlsym(egl, "eglChooseConfig");
  angle_pbuffer = dlsym(egl, "eglCreatePbufferSurface");
  angle_swap = dlsym(egl, "eglSwapBuffers");
  angle_destroy = dlsym(egl, "eglDestroySurface");
  angle_current_context = dlsym(egl, "eglGetCurrentContext");
  angle_current_surface = dlsym(egl, "eglGetCurrentSurface");
  angle_query_context = dlsym(egl, "eglQueryContext");
  get_int = dlsym(gles, "glGetIntegerv");
  pixel_store = dlsym(gles, "glPixelStorei");
  bind_buffer = dlsym(gles, "glBindBuffer");
  bind_framebuffer = dlsym(gles, "glBindFramebuffer");
  read_pixels = dlsym(gles, "glReadPixels");
  fprintf(stderr, "[apksim] native GLES: %s\n", dir);
}

void native_gles_init(void *jenv) {
  if (helper || !getenv("APKSIM_GLES_DIR")) return;
  JNIEnv *env = jenv;
  jclass local = (*env)->FindClass(env, "dev/apksim/video/NativeGlesSurface");
  if (!local) {
    (*env)->ExceptionClear(env);
    return;
  }
  size_method = (*env)->GetStaticMethodID(env, local, "size", "(Landroid/view/Surface;)[I");
  present_method = size_method ? (*env)->GetStaticMethodID(
      env, local, "present", "(Landroid/view/Surface;Ljava/nio/ByteBuffer;II)V") : NULL;
  if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
  if (present_method) {
    (*env)->GetJavaVM(env, &vm);
    helper = (*env)->NewGlobalRef(env, local);
  }
  (*env)->DeleteLocalRef(env, local);
}

static void detach_thread(void *unused) {
  (void)unused;
  (*vm)->DetachCurrentThread(vm);
}

static void make_key(void) { pthread_key_create(&attached_key, detach_thread); }

static JNIEnv *current_env(void) {
  JNIEnv *env = NULL;
  if (!vm || !helper) return NULL;
  if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) == JNI_OK) return env;
  pthread_once(&attached_once, make_key);
  if ((*vm)->AttachCurrentThreadAsDaemon(vm, (void **)&env, NULL) != JNI_OK) return NULL;
  pthread_setspecific(attached_key, (void *)1);
  return env;
}

static Window *from_surface(JNIEnv *env, jobject surface) {
  if (!helper || !surface) return NULL;
  jintArray size = (*env)->CallStaticObjectMethod(env, helper, size_method, surface);
  if ((*env)->ExceptionCheck(env)) {
    (*env)->ExceptionDescribe(env);
    return NULL;
  }
  if (!size) return NULL;
  jint values[2];
  (*env)->GetIntArrayRegion(env, size, 0, 2, values);
  (*env)->DeleteLocalRef(env, size);
  if ((*env)->ExceptionCheck(env)) return NULL;
  if (values[0] <= 0 || values[1] <= 0 || (int64_t)values[0] * values[1] > 4096 * 4096) return NULL;
  Window *window = malloc(sizeof *window);
  if (!window) return NULL;
  window->surface = (*env)->NewGlobalRef(env, surface);
  if (!window->surface) { free(window); return NULL; }
  atomic_init(&window->refs, 1);
  window->width = values[0];
  window->height = values[1];
  return window;
}

static void acquire(Window *window) { if (window) atomic_fetch_add(&window->refs, 1); }

static void release(Window *window) {
  if (!window || atomic_fetch_sub(&window->refs, 1) != 1) return;
  JNIEnv *env = current_env();
  if (env) (*env)->DeleteGlobalRef(env, window->surface);
  free(window);
}

static int width(Window *window) { return window ? window->width : 0; }
static int height(Window *window) { return window ? window->height : 0; }
static int window_format(Window *window) { return window ? WINDOW_FORMAT_RGBA_8888 : -1; }

static EglBool choose_config(Display display, const EglInt *attributes, Config *configs,
                             EglInt count, EglInt *available) {
  EglInt pbuffer[131];
  size_t dest = 0;
  int has_surface_type = 0;
  for (size_t i = 0; attributes && attributes[i] != EGL_NONE; i += 2) {
    if (dest + 4 >= sizeof pbuffer / sizeof pbuffer[0]) return 0;
    EglInt key = attributes[i], value = attributes[i + 1];
    if (key == EGL_RECORDABLE_ANDROID) continue;
    if (key == EGL_SURFACE_TYPE) {
      has_surface_type = 1;
      if (value != -1 && (value & EGL_WINDOW_BIT)) value = (value & ~EGL_WINDOW_BIT) | EGL_PBUFFER_BIT;
    }
    pbuffer[dest++] = key;
    pbuffer[dest++] = value;
  }
  if (!has_surface_type) {
    pbuffer[dest++] = EGL_SURFACE_TYPE;
    pbuffer[dest++] = EGL_PBUFFER_BIT;
  }
  pbuffer[dest] = EGL_NONE;
  return angle_choose(display, pbuffer, configs, count, available);
}

static Surface create_window_surface(Display display, Config config, Window *window, const EglInt *attributes) {
  (void)attributes;
  if (!window) return NULL;
  EglInt size[] = {EGL_WIDTH, window->width, EGL_HEIGHT, window->height, EGL_NONE};
  Output *out = malloc(sizeof *out);
  if (!out) return NULL;
  Surface surface = angle_pbuffer(display, config, size);
  if (!surface) { free(out); return NULL; }
  acquire(window);
  pthread_mutex_lock(&outputs_lock);
  *out = (Output){surface, window, outputs};
  outputs = out;
  pthread_mutex_unlock(&outputs_lock);
  return surface;
}

static EglBool destroy_surface(Display display, Surface surface) {
  if (!angle_destroy(display, surface)) return 0;
  pthread_mutex_lock(&outputs_lock);
  Output **link = &outputs;
  while (*link && (*link)->surface != surface) link = &(*link)->next;
  Output *out = *link;
  if (out) *link = out->next;
  pthread_mutex_unlock(&outputs_lock);
  if (out) { release(out->window); free(out); }
  return 1;
}

static uint32_t swap_red_blue(uint32_t rgba) {
  return (rgba & 0xff00ff00u) | ((rgba & 0xffu) << 16) | ((rgba >> 16) & 0xffu);
}

static void read_window(int version, int width, int height, uint32_t *pixels) {
  const unsigned pack_fields[] = {GL_PACK_ALIGNMENT, GL_PACK_ROW_LENGTH, GL_PACK_SKIP_ROWS, GL_PACK_SKIP_PIXELS};
  int pack[4] = {4}, pack_buffer = 0, framebuffer = 0;
  int fields = version >= 3 ? 4 : 1;
  for (int i = 0; i < fields; i++) {
    get_int(pack_fields[i], &pack[i]);
    pixel_store(pack_fields[i], i == 0 ? 1 : 0);
  }
  unsigned target = version >= 3 ? GL_READ_FRAMEBUFFER : GL_FRAMEBUFFER;
  get_int(version >= 3 ? GL_READ_FRAMEBUFFER_BINDING : GL_FRAMEBUFFER_BINDING, &framebuffer);
  bind_framebuffer(target, 0);
  if (version >= 3) {
    get_int(GL_PIXEL_PACK_BUFFER_BINDING, &pack_buffer);
    bind_buffer(GL_PIXEL_PACK_BUFFER, 0);
  }
  read_pixels(0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
  if (version >= 3) bind_buffer(GL_PIXEL_PACK_BUFFER, pack_buffer);
  bind_framebuffer(target, framebuffer);
  for (int i = 0; i < fields; i++) pixel_store(pack_fields[i], pack[i]);
}

static void present(Display display, Surface surface, Window *window) {
  if (angle_current_surface(EGL_READ) != surface) return;
  void *context = angle_current_context();
  EglInt version;
  if (!context || !angle_query_context(display, context, EGL_CONTEXT_CLIENT_VERSION, &version)) return;
  JNIEnv *env = current_env();
  if (!env) return;
  int w = window->width, h = window->height;
  size_t bytes = (size_t)w * h * sizeof(uint32_t);
  // debt: Read back the ANGLE pbuffer. A shared GPU surface would avoid the per-frame copy.
  uint32_t *pixels = calloc((size_t)w * h, sizeof(*pixels));
  if (!pixels) return;
  read_window(version, w, h, pixels);
  for (int y = 0; y <= (h - 1) / 2; y++) {
    uint32_t *first = pixels + (size_t)y * w;
    uint32_t *last = pixels + (size_t)(h - 1 - y) * w;
    for (int x = 0; x < w; x++) {
      uint32_t top = first[x], bottom = last[x];
      first[x] = swap_red_blue(bottom);
      last[x] = swap_red_blue(top);
    }
  }
  jobject buffer = (*env)->NewDirectByteBuffer(env, pixels, bytes);
  if (buffer) {
    (*env)->CallStaticVoidMethod(env, helper, present_method, window->surface, buffer, w, h);
    (*env)->DeleteLocalRef(env, buffer);
  }
  if ((*env)->ExceptionCheck(env)) (*env)->ExceptionDescribe(env);
  free(pixels);
}

static EglBool swap_buffers(Display display, Surface surface) {
  Window *window = NULL;
  pthread_mutex_lock(&outputs_lock);
  for (Output *out = outputs; out; out = out->next) {
    if (out->surface != surface) continue;
    window = out->window;
    acquire(window);
    break;
  }
  pthread_mutex_unlock(&outputs_lock);
  if (window) { present(display, surface, window); release(window); }
  return angle_swap(display, surface);
}

static void *angle_address(const char *name) {
  void *symbol = dlsym(name[0] == 'e' ? egl : gles, name);
  return symbol ? symbol : angle_proc(name);
}

void *native_gles_lookup(const char *name) {
  if (strncmp(name, "egl", 3) && !(name[0] == 'g' && name[1] == 'l' && name[2] >= 'A' && name[2] <= 'Z')
      && strncmp(name, "ANativeWindow_", 14)) return NULL;
  pthread_once(&angle_once, load_angle);
  if (!angle_proc || !angle_choose || !angle_pbuffer || !angle_swap || !angle_destroy || !angle_current_context
      || !angle_current_surface || !angle_query_context || !get_int || !pixel_store || !bind_buffer
      || !bind_framebuffer || !read_pixels) return NULL;
  if (!strcmp(name, "eglGetProcAddress")) return native_gles_lookup;
  if (!strcmp(name, "eglChooseConfig")) return choose_config;
  if (!strcmp(name, "eglCreateWindowSurface")) return create_window_surface;
  if (!strcmp(name, "eglDestroySurface")) return destroy_surface;
  if (!strcmp(name, "eglSwapBuffers")) return swap_buffers;
  if (!strcmp(name, "ANativeWindow_fromSurface")) return from_surface;
  if (!strcmp(name, "ANativeWindow_acquire")) return acquire;
  if (!strcmp(name, "ANativeWindow_release")) return release;
  if (!strcmp(name, "ANativeWindow_getWidth")) return width;
  if (!strcmp(name, "ANativeWindow_getHeight")) return height;
  if (!strcmp(name, "ANativeWindow_getFormat")) return window_format;
  if (!strncmp(name, "ANativeWindow_", 14)) return NULL;
  return angle_address(name);
}
