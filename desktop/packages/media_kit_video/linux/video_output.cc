// This file is a part of media_kit
// (https://github.com/media-kit/media-kit).
//
// Copyright © 2021 & onwards, Hitesh Kumar Saini <saini123hitesh@gmail.com>.
// All rights reserved.
// Use of this source code is governed by MIT license that can be found in the
// LICENSE file.

#include "include/media_kit_video/video_output.h"
#include "include/media_kit_video/texture_gl.h"
#include "include/media_kit_video/texture_sw.h"

#include <epoxy/egl.h>
#include <epoxy/glx.h>
#include <gdk/gdkwayland.h>
#include <gdk/gdkx.h>

struct _VideoOutput {
  GObject parent_instance;
  TextureGL* texture_gl;
  EGLDisplay egl_display; /* EGL display for mpv rendering (shared with flutter). */
  EGLContext egl_context; /* Isolated EGL context (non-shared). */
  EGLSurface egl_surface; /* Place holder surface for activating egl context */
  guint8* pixel_buffer;
  TextureSW* texture_sw;
  GMutex mutex; /* Only used in S/W rendering. */
  mpv_handle* handle;
  mpv_render_context* render_context;
  gint64 width;
  gint64 height;
  VideoOutputConfiguration configuration;
  TextureUpdateCallback texture_update_callback;
  gpointer texture_update_callback_context;
  FlTextureRegistrar* texture_registrar;
  gboolean destroyed;
  gboolean hw_failed; /* H/W rendering is impossible; S/W fallback is active. */
  guint kick_source;  /* Periodic mark until lazy H/W init has run once. */
};

G_DEFINE_TYPE(VideoOutput, video_output, G_TYPE_OBJECT)

static void video_output_dispose(GObject* object) {
  VideoOutput* self = VIDEO_OUTPUT(object);
  self->destroyed = TRUE;
  if (self->kick_source != 0) {
    g_source_remove(self->kick_source);
    self->kick_source = 0;
  }
  
  // Make sure that no more callbacks are invoked from mpv.
  if (self->render_context) {
    mpv_render_context_set_update_callback(self->render_context, NULL, NULL);
  }

  // H/W
  if (self->texture_gl) {
    fl_texture_registrar_unregister_texture(self->texture_registrar,
                                            FL_TEXTURE(self->texture_gl));
    
    // Save Flutter's current context before cleanup
    EGLDisplay current_display = eglGetCurrentDisplay();
    EGLContext flutter_context = eglGetCurrentContext();
    EGLSurface flutter_draw_surface = eglGetCurrentSurface(EGL_DRAW);
    EGLSurface flutter_read_surface = eglGetCurrentSurface(EGL_READ);
    
    // Free mpv_render_context with our own isolated EGL context
    if (self->render_context != NULL) {
      if (self->egl_context != EGL_NO_CONTEXT) {
        eglMakeCurrent(self->egl_display, EGL_NO_SURFACE, EGL_NO_SURFACE, self->egl_context);
      }
      mpv_render_context_free(self->render_context);
      self->render_context = NULL;
      
      // Restore Flutter's context
      if (flutter_context != EGL_NO_CONTEXT) {
        eglMakeCurrent(current_display, flutter_draw_surface, flutter_read_surface, flutter_context);
      }
    }
    
    // Clean up EGL resources
    if (self->egl_context != EGL_NO_CONTEXT) {
      eglDestroyContext(self->egl_display, self->egl_context);
      self->egl_context = EGL_NO_CONTEXT;
    }
    
    g_object_unref(self->texture_gl);
  }
  // S/W
  if (self->texture_sw) {
    fl_texture_registrar_unregister_texture(self->texture_registrar,
                                            FL_TEXTURE(self->texture_sw));
    g_free(self->pixel_buffer);
    g_object_unref(self->texture_sw);
    if (self->render_context != NULL) {
      mpv_render_context_free(self->render_context);
      self->render_context = NULL;
    }
  }
  
  g_mutex_clear(&self->mutex);
  G_OBJECT_CLASS(video_output_parent_class)->dispose(object);
}

static void video_output_class_init(VideoOutputClass* klass) {
  G_OBJECT_CLASS(klass)->dispose = video_output_dispose;
}

static void video_output_init(VideoOutput* self) {
  self->texture_gl = NULL;
  self->egl_display = EGL_NO_DISPLAY;
  self->egl_context = EGL_NO_CONTEXT;
  self->egl_surface = EGL_NO_SURFACE;
  self->texture_sw = NULL;
  self->pixel_buffer = NULL;
  self->handle = NULL;
  self->render_context = NULL;
  self->width = 0;
  self->height = 0;
  self->configuration = VideoOutputConfiguration{};
  self->texture_update_callback = NULL;
  self->texture_update_callback_context = NULL;
  self->texture_registrar = NULL;
  self->destroyed = FALSE;
  self->hw_failed = FALSE;
  g_mutex_init(&self->mutex);
}

#ifdef MPV_RENDER_API_TYPE_SW
// Sets up the S/W rendering fallback. Must be called on the platform (GTK
// main loop) thread: texture registration & |mpv_render_context| creation
// are serialized with |video_output_dispose| there.
static gboolean video_output_setup_sw(VideoOutput* self) {
  g_printerr("media_kit: VideoOutput: S/W rendering.\n");
  // Rescale the fixed size (if any) to fit the S/W pixel buffer.
  if (self->width > 0 && self->height > 0) {
    const gdouble scale = MIN((gdouble)SW_RENDERING_MAX_WIDTH / (gdouble)self->width,
                              (gdouble)SW_RENDERING_MAX_HEIGHT / (gdouble)self->height);
    if (scale < 1.0) {
      self->width = (gint64)(self->width * scale);
      self->height = (gint64)(self->height * scale);
    }
  }
  self->pixel_buffer = g_new0(guint8, SW_RENDERING_PIXEL_BUFFER_SIZE);
  self->texture_sw = texture_sw_new(self);
  if (fl_texture_registrar_register_texture(self->texture_registrar,
                                            FL_TEXTURE(self->texture_sw))) {
    mpv_render_param params[] = {
        {MPV_RENDER_PARAM_API_TYPE, (void*)MPV_RENDER_API_TYPE_SW},
        {MPV_RENDER_PARAM_INVALID, (void*)0},
    };
    if (mpv_render_context_create(&self->render_context, self->handle,
                                  params) == 0) {
      mpv_render_context_set_update_callback(
          self->render_context,
          [](void* data) {
            gdk_threads_add_idle(
                [](gpointer data) -> gboolean {
                  VideoOutput* self = (VideoOutput*)data;
                  if (self->destroyed) {
                    return FALSE;
                  }
                  g_mutex_lock(&self->mutex);
                  gint64 width = video_output_get_width(self);
                  gint64 height = video_output_get_height(self);
                  if (width > 0 && height > 0) {
                    gint32 size[]{(gint32)width, (gint32)height};
                    gint32 pitch = 4 * (gint32)width;
                    mpv_render_param params[]{
                        {MPV_RENDER_PARAM_SW_SIZE, size},
                        {MPV_RENDER_PARAM_SW_FORMAT, (void*)"rgb0"},
                        {MPV_RENDER_PARAM_SW_STRIDE, &pitch},
                        {MPV_RENDER_PARAM_SW_POINTER, self->pixel_buffer},
                        {MPV_RENDER_PARAM_INVALID, (void*)0},
                    };
                    mpv_render_context_render(self->render_context, params);
                    fl_texture_registrar_mark_texture_frame_available(
                        self->texture_registrar,
                        FL_TEXTURE(self->texture_sw));
                  }
                  g_mutex_unlock(&self->mutex);
                  return FALSE;
                },
                data);
          },
          self);
      // Notify Dart about the new texture ID: the H/W texture is a stub now.
      video_output_notify_texture_update(self);
      return TRUE;
    }
  }
  return FALSE;
}

// Falls back to S/W rendering from an arbitrary (raster) thread: the actual
// setup is deferred to the platform thread via the GTK main loop.
static void video_output_fallback_to_sw(VideoOutput* self) {
  if (self->hw_failed) {
    return;
  }
  self->hw_failed = TRUE;
  g_idle_add(
      [](gpointer data) -> gboolean {
        VideoOutput* self = (VideoOutput*)data;
        if (!self->destroyed) {
          video_output_setup_sw(self);
        }
        return FALSE;
      },
      self);
}
#endif

// Lazily initializes H/W rendering. Must be called on Flutter's raster
// thread (from |texture_gl_populate_texture|), where Flutter's EGL context
// is current: since Flutter 3.38 the EGL context is no longer current on the
// platform thread (media-kit/media-kit#1404). Returns FALSE after falling
// back to S/W rendering.
gboolean video_output_ensure_hw_rendering(VideoOutput* self) {
#ifdef MPV_RENDER_API_TYPE_SW
  if (self->hw_failed || self->texture_sw != NULL) {
    return FALSE;
  }
#endif
  if (self->egl_context != EGL_NO_CONTEXT) {
    return TRUE;
  }

  EGLDisplay flutter_display = eglGetCurrentDisplay();
  EGLContext flutter_context = eglGetCurrentContext();
  EGLSurface flutter_draw_surface = eglGetCurrentSurface(EGL_DRAW);
  EGLSurface flutter_read_surface = eglGetCurrentSurface(EGL_READ);

  if (flutter_display == EGL_NO_DISPLAY ||
      flutter_context == EGL_NO_CONTEXT) {
    g_printerr("media_kit: VideoOutput: EGL display or context is invalid.\n");
#ifdef MPV_RENDER_API_TYPE_SW
    video_output_fallback_to_sw(self);
#endif
    return FALSE;
  }

  self->egl_display = flutter_display;

  // Bind OpenGL ES API (Flutter uses OpenGL ES on Linux)
  eglBindAPI(EGL_OPENGL_ES_API);

  // Query Flutter's EGL config and reuse it for compatibility
  EGLConfig config = NULL;
  EGLint config_id = 0;

  if (eglQueryContext(self->egl_display, flutter_context, EGL_CONFIG_ID, &config_id)) {
    g_print("media_kit: VideoOutput: Flutter's EGL config ID: %d\n", config_id);

    // Get Flutter's exact config
    EGLint num_configs = 0;
    EGLint config_attribs[] = { EGL_CONFIG_ID, config_id, EGL_NONE };

    if (eglChooseConfig(self->egl_display, config_attribs, &config, 1, &num_configs) && num_configs > 0) {
      g_print("media_kit: VideoOutput: Using Flutter's EGL config.\n");
    } else {
      g_printerr("media_kit: VideoOutput: Failed to get Flutter's EGL config by ID.\n");
      config = NULL;
    }
  } else {
    g_printerr("media_kit: VideoOutput: Failed to query Flutter's EGL config ID.\n");
  }

  if (config == NULL) {
    g_printerr("media_kit: VideoOutput: Could not obtain Flutter's EGL config.\n");
#ifdef MPV_RENDER_API_TYPE_SW
    video_output_fallback_to_sw(self);
#endif
    return FALSE;
  }

  // Create an isolated EGL context (NOT shared with Flutter)
  // This prevents OpenGL state pollution and resource contention
  EGLint context_attribs[] = {
      EGL_CONTEXT_CLIENT_VERSION, 2,
      EGL_NONE,
  };

  self->egl_context = eglCreateContext(self->egl_display, config,
                                       EGL_NO_CONTEXT, context_attribs);

  if (self->egl_context == EGL_NO_CONTEXT) {
    g_printerr("media_kit: VideoOutput: Failed to create isolated EGL context. Error: 0x%x\n", eglGetError());
#ifdef MPV_RENDER_API_TYPE_SW
    video_output_fallback_to_sw(self);
#endif
    return FALSE;
  }

  // Make our isolated context current for initialization (surfaceless)
  if (!eglMakeCurrent(self->egl_display, EGL_NO_SURFACE, EGL_NO_SURFACE, self->egl_context)) {
    g_printerr("media_kit: VideoOutput: Failed to make isolated EGL context current. Error: 0x%x\n", eglGetError());
    eglDestroyContext(self->egl_display, self->egl_context);
    self->egl_context = EGL_NO_CONTEXT;
#ifdef MPV_RENDER_API_TYPE_SW
    video_output_fallback_to_sw(self);
#endif
    return FALSE;
  }

  // Initialize mpv with our isolated EGL context
  mpv_opengl_init_params gl_init_params{
      [](auto, auto name) {
        return (void*)eglGetProcAddress(name);
      },
      NULL,
  };

  mpv_render_param params[] = {
      {MPV_RENDER_PARAM_API_TYPE, (void*)MPV_RENDER_API_TYPE_OPENGL},
      {MPV_RENDER_PARAM_OPENGL_INIT_PARAMS, (void*)&gl_init_params},
      {MPV_RENDER_PARAM_INVALID, (void*)0},
      {MPV_RENDER_PARAM_INVALID, (void*)0},
  };

  // VAAPI acceleration requires passing X11/Wayland display
  GdkDisplay* display = gdk_display_get_default();
  if (GDK_IS_WAYLAND_DISPLAY(display)) {
    params[2].type = MPV_RENDER_PARAM_WL_DISPLAY;
    params[2].data = gdk_wayland_display_get_wl_display(display);
  } else if (GDK_IS_X11_DISPLAY(display)) {
    params[2].type = MPV_RENDER_PARAM_X11_DISPLAY;
    params[2].data = gdk_x11_display_get_xdisplay(display);
  }

  self->render_context = NULL;
  const int result = mpv_render_context_create(&self->render_context, self->handle, params);

  // Restore Flutter's context
  eglMakeCurrent(flutter_display, flutter_draw_surface, flutter_read_surface, flutter_context);

  if (result != 0) {
    g_printerr("media_kit: VideoOutput: Failed to create mpv_render_context.\n");
    eglDestroyContext(self->egl_display, self->egl_context);
    self->egl_context = EGL_NO_CONTEXT;
#ifdef MPV_RENDER_API_TYPE_SW
    video_output_fallback_to_sw(self);
#endif
    return FALSE;
  }

  mpv_render_context_set_update_callback(
      self->render_context,
      [](void* data) {
        VideoOutput* self = (VideoOutput*)data;
        if (self->destroyed) {
          return;
        }
        fl_texture_registrar_mark_texture_frame_available(
            self->texture_registrar, FL_TEXTURE(self->texture_gl));
      },
      self);

  g_print("media_kit: VideoOutput: H/W rendering with isolated EGL context.\n");
  return TRUE;
}

// Flutter drops a "frame available" mark that arrives before the |Texture|
// widget has been mounted: the flag is consumed by a frame that does not paint
// the texture yet. The mpv update callback that normally marks the texture is
// only installed by the lazy initialization inside |populate| itself, so keep
// marking until it runs at least once (either H/W init succeeds or S/W
// fallback replaced this texture).
static gboolean video_output_kick_populate(gpointer data) {
  VideoOutput* self = (VideoOutput*)data;
  if (self->destroyed || self->hw_failed || self->texture_sw != NULL ||
      self->egl_context != EGL_NO_CONTEXT) {
    self->kick_source = 0;
    return G_SOURCE_REMOVE;
  }
  fl_texture_registrar_mark_texture_frame_available(
      self->texture_registrar, FL_TEXTURE(self->texture_gl));
  return G_SOURCE_CONTINUE;
}

VideoOutput* video_output_new(FlTextureRegistrar* texture_registrar,
                              FlView* view,
                              gint64 handle,
                              VideoOutputConfiguration configuration) {
  VideoOutput* self = VIDEO_OUTPUT(g_object_new(video_output_get_type(), NULL));
  self->texture_registrar = texture_registrar;
  self->handle = (mpv_handle*)handle;
  self->width = configuration.width;
  self->height = configuration.height;
  self->configuration = configuration;
#ifndef MPV_RENDER_API_TYPE_SW
  // MPV_RENDER_API_TYPE_SW must be available for S/W rendering.
  if (!self->configuration.enable_hardware_acceleration) {
    g_printerr("media_kit: VideoOutput: S/W rendering is not supported.\n");
  }
  self->configuration.enable_hardware_acceleration = TRUE;
#endif
  mpv_set_option_string(self->handle, "video-sync", "audio");
  // Causes frame drops with `pulse` audio output. (SlotSun/dart_simple_live#42)
  // mpv_set_option_string(self->handle, "video-timing-offset", "0");
  // H/W rendering is initialized lazily on Flutter's raster thread (see
  // |video_output_ensure_hw_rendering|): since Flutter 3.38 the EGL context
  // is no longer current on the platform thread (media-kit/media-kit#1404).
  // The |TextureGL| is registered up-front so Dart receives a texture ID
  // immediately; its |populate| callback performs the actual initialization
  // on the raster thread & falls back to S/W rendering if it fails.
  if (self->configuration.enable_hardware_acceleration) {
    self->texture_gl = texture_gl_new(self);
    if (!fl_texture_registrar_register_texture(texture_registrar,
                                               FL_TEXTURE(self->texture_gl))) {
      g_printerr("media_kit: VideoOutput: Failed to register texture.\n");
      g_object_unref(self->texture_gl);
      self->texture_gl = NULL;
#ifdef MPV_RENDER_API_TYPE_SW
      video_output_setup_sw(self);
#endif
    } else {
      // Kick the first |populate|: it runs on Flutter's raster thread and
      // performs the lazy H/W initialization. The initial mark alone can be
      // dropped by the engine before the Dart |Texture| widget is mounted, so
      // repeat it until initialization has actually happened.
      self->kick_source = g_timeout_add(50, video_output_kick_populate, self);
    }
  } else {
#ifdef MPV_RENDER_API_TYPE_SW
    video_output_setup_sw(self);
#endif
  }
  return self;
}

void video_output_set_texture_update_callback(
    VideoOutput* self,
    TextureUpdateCallback texture_update_callback,
    gpointer texture_update_callback_context) {
  self->texture_update_callback = texture_update_callback;
  self->texture_update_callback_context = texture_update_callback_context;
  // Notify initial dimensions as (1, 1) if |width| & |height| are 0 i.e.
  // texture & video frame size is based on playing file's resolution. This
  // will make sure that `Texture` widget on Flutter's widget tree is actually
  // mounted & |fl_texture_registrar_mark_texture_frame_available| actually
  // invokes the |TextureGL| or |TextureSW| callbacks. Otherwise it will be a
  // never ending deadlock where no video frames are ever rendered.
  gint64 texture_id = video_output_get_texture_id(self);
  if (self->width == 0 || self->height == 0) {
    self->texture_update_callback(texture_id, 1, 1,
                                  self->texture_update_callback_context);
  } else {
    self->texture_update_callback(texture_id, self->width, self->height,
                                  self->texture_update_callback_context);
  }
}

void video_output_set_size(VideoOutput* self, gint64 width, gint64 height) {
  // Ideally, a mutex should be used here & |video_output_get_width| +
  // |video_output_get_height|. However, that is throwing everything into a
  // deadlock. Flutter itself seems to have some synchronization mechanism in
  // rendering & platform channels AFAIK.

  // H/W
  if (self->texture_gl) {
    self->width = width;
    self->height = height;
  }
  // S/W
  if (self->texture_sw) {
    self->width = CLAMP(width, 0, SW_RENDERING_MAX_WIDTH);
    self->height = CLAMP(height, 0, SW_RENDERING_MAX_HEIGHT);
  }
}

mpv_render_context* video_output_get_render_context(VideoOutput* self) {
  return self->render_context;
}

EGLDisplay video_output_get_egl_display(VideoOutput* self) {
  return self->egl_display;
}

EGLContext video_output_get_egl_context(VideoOutput* self) {
  return self->egl_context;
}

EGLSurface video_output_get_egl_surface(VideoOutput* self) {
  return self->egl_surface;
}

guint8* video_output_get_pixel_buffer(VideoOutput* self) {
  return self->pixel_buffer;
}

gint64 video_output_get_width(VideoOutput* self) {
  // Fixed width.
  if (self->width) {
    // The fixed size may have been set before the S/W fallback became
    // active; make sure it fits the S/W pixel buffer.
    if (self->texture_sw != NULL) {
      return CLAMP(self->width, 0, SW_RENDERING_MAX_WIDTH);
    }
    return self->width;
  }

  // Video resolution dependent width.
  gint64 width = 0;
  gint64 height = 0;

  mpv_node params;
  mpv_get_property(self->handle, "video-out-params", MPV_FORMAT_NODE, &params);

  int64_t dw = 0, dh = 0, rotate = 0;
  if (params.format == MPV_FORMAT_NODE_MAP) {
    for (int32_t i = 0; i < params.u.list->num; i++) {
      char* key = params.u.list->keys[i];
      auto value = params.u.list->values[i];
      if (value.format == MPV_FORMAT_INT64) {
        if (strcmp(key, "dw") == 0) {
          dw = value.u.int64;
        }
        if (strcmp(key, "dh") == 0) {
          dh = value.u.int64;
        }
        if (strcmp(key, "rotate") == 0) {
          rotate = value.u.int64;
        }
      }
    }
    mpv_free_node_contents(&params);
  }

  width = rotate == 0 || rotate == 180 ? dw : dh;
  height = rotate == 0 || rotate == 180 ? dh : dw;

  if (self->texture_sw != NULL && width > 0 && height > 0) {
    // Scale down to fit within the S/W pixel buffer while maintaining the
    // aspect ratio. (Integer arithmetic broke e.g. portrait videos.)
    if (width >= SW_RENDERING_MAX_WIDTH || height >= SW_RENDERING_MAX_HEIGHT) {
      const gdouble scale =
          MIN((gdouble)SW_RENDERING_MAX_WIDTH / (gdouble)width,
              (gdouble)SW_RENDERING_MAX_HEIGHT / (gdouble)height);
      return (gint64)((gdouble)width * scale);
    }
  }

  return width;
}

gint64 video_output_get_height(VideoOutput* self) {
  // Fixed height.
  if (self->width) {
    // The fixed size may have been set before the S/W fallback became
    // active; make sure it fits the S/W pixel buffer.
    if (self->texture_sw != NULL) {
      return CLAMP(self->height, 0, SW_RENDERING_MAX_HEIGHT);
    }
    return self->height;
  }

  // Video resolution dependent height.
  gint64 width = 0;
  gint64 height = 0;

  mpv_node params;
  mpv_get_property(self->handle, "video-out-params", MPV_FORMAT_NODE, &params);

  int64_t dw = 0, dh = 0, rotate = 0;
  if (params.format == MPV_FORMAT_NODE_MAP) {
    for (int32_t i = 0; i < params.u.list->num; i++) {
      char* key = params.u.list->keys[i];
      auto value = params.u.list->values[i];
      if (value.format == MPV_FORMAT_INT64) {
        if (strcmp(key, "dw") == 0) {
          dw = value.u.int64;
        }
        if (strcmp(key, "dh") == 0) {
          dh = value.u.int64;
        }
        if (strcmp(key, "rotate") == 0) {
          rotate = value.u.int64;
        }
      }
    }
    mpv_free_node_contents(&params);
  }

  width = rotate == 0 || rotate == 180 ? dw : dh;
  height = rotate == 0 || rotate == 180 ? dh : dw;

  if (self->texture_sw != NULL && width > 0 && height > 0) {
    // Scale down to fit within the S/W pixel buffer while maintaining the
    // aspect ratio. (Integer arithmetic broke e.g. portrait videos.)
    if (width >= SW_RENDERING_MAX_WIDTH || height >= SW_RENDERING_MAX_HEIGHT) {
      const gdouble scale =
          MIN((gdouble)SW_RENDERING_MAX_WIDTH / (gdouble)width,
              (gdouble)SW_RENDERING_MAX_HEIGHT / (gdouble)height);
      return (gint64)((gdouble)height * scale);
    }
  }

  return height;
}

gint64 video_output_get_texture_id(VideoOutput* self) {
  // S/W (runtime fallback): the S/W texture replaces the H/W stub.
  if (self->texture_sw) {
    return (gint64)self->texture_sw;
  }
  // H/W
  if (self->texture_gl) {
    return (gint64)self->texture_gl;
  }
  // S/W
  if (self->texture_sw) {
    return (gint64)self->texture_sw;
  }
  g_assert_not_reached();
  return -1;
}

void video_output_notify_texture_update(VideoOutput* self) {
  gint64 id = video_output_get_texture_id(self);
  gint64 width = video_output_get_width(self);
  gint64 height = video_output_get_height(self);
  gpointer context = self->texture_update_callback_context;
  if (self->texture_update_callback != NULL) {
    self->texture_update_callback(id, width, height, context);
  }
}
