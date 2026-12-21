// SPDX-License-Identifier: GPL-2.0-or-later
// Chameleon presenter: receives AHardwareBuffers + acquire fences from one
// xodos2 producer over a SOCK_SEQPACKET socket and shows them on an
// ASurfaceControl child of the activity's SurfaceView. In direct mode nothing
// is copied: SurfaceFlinger (and usually an HWC overlay) reads the producer's
// buffer.
//
// Copy mode (CHAM_HELLO_COPY, used by the KWin shim): the producer reuses a
// buffer as soon as the next frame is latched, KMS-style, while
// SurfaceFlinger still scans it out for one more vsync. Each frame is then
// blitted on the GPU into a small presenter-owned pool and the pool buffer is
// shown instead.
//
// Protocol: common/chameleon_proto.h.

#include <android/hardware_buffer.h>
#include <android/log.h>
#include <android/native_window_jni.h>
#include <android/surface_control.h>
#define EGL_EGLEXT_PROTOTYPES
#define GL_GLEXT_PROTOTYPES
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include <dlfcn.h>
#include <errno.h>
#include <jni.h>
#include <poll.h>
#include <pthread.h>
#include <sys/eventfd.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <cstdlib>
#include <deque>
#include <mutex>
#include <string>
#include <thread>

#include "cham_io.h"
#include "chameleon_proto.h"

#define TAG "Chameleon"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

constexpr uint32_t kMaxBuffers = 64;

constexpr int kPoolSize = 6; // shown + up to two waiting in Android + ones still being released + the new copy

struct Buffer {
    AHardwareBuffer *ahb = nullptr;
    int32_t width = 0;
    int32_t height = 0;
    // Copy mode only: the producer buffer as a blit source.
    EGLImageKHR image = EGL_NO_IMAGE_KHR;
    GLuint tex = 0, fbo = 0;
};

// Copy mode: presenter-owned buffers that SurfaceFlinger actually shows.
struct PoolBuf {
    AHardwareBuffer *ahb = nullptr;
    EGLImageKHR image = EGL_NO_IMAGE_KHR;
    GLuint tex = 0, fbo = 0;
    int32_t width = 0, height = 0;
    bool held = false;      // on screen or queued in SurfaceFlinger
    int release_fence = -1; // must signal before we draw into it again
    uint64_t serial = 0;    // guards against callbacks for a reallocated slot
};

// The producer's connection. Messages go out under g_send_lock alone,
// which only keeps g_client open while one is sent; a SOCK_SEQPACKET message
// goes whole, so senders on several threads don't interleave. Input (UI
// thread) and Android's latch callbacks (binder threads) don't wait for the
// presenting work below. Both are changed under g_lock and g_send_lock, in
// that order, and may be read under either.
std::mutex g_send_lock;
int g_client = -1;
std::atomic<uint64_t> g_client_gen{0};  // bumped per connection; stale callbacks are dropped

// All state below is guarded by g_lock. SurfaceFlinger completion callbacks
// arrive on binder threads, surface events on the UI thread, protocol
// messages on the server thread.
std::mutex g_lock;
ASurfaceControl *g_sc = nullptr;
int32_t g_width = 0, g_height = 0, g_refresh_mhz = 60000;
int32_t g_window_width = 0, g_window_height = 0;  // the whole window, also under the keyboard
Buffer g_buffers[kMaxBuffers];
int64_t g_displayed = -1;   // buffer id currently latched on g_sc
float g_frame_rate_vote = 0; // Hz; applied to g_sc on the next transaction
bool g_vote_dirty = false;
bool g_copy_mode = false;    // negotiated per connection via HELLO
bool g_screen_off = false;   // the producer turned its screen off (CHAM_SCREEN)
// Android's text is the desktop's clipboard: its CHAM_CLIPBOARD_OFFER (a), or
// -1 since the desktop copied. Offered again to each producer that connects.
int g_clip_offer = -1;
PoolBuf g_pool[kPoolSize];
int64_t g_pool_displayed = -1;
// The pool buffer on screen when the surface went away (app in the
// background), shown again on the next surface: KWin only draws when
// something changes, so it may send nothing new for a long time.
int64_t g_pool_last = -1;
uint64_t g_pool_last_serial = 0;
uint64_t g_pool_last_gen = 0;
uint64_t g_pool_serial = 0;
int32_t g_frame_width = 0, g_frame_height = 0;  // the producer's last frame, for placing the cursor
// The producer's next frame when its buffer doesn't make the whole frame
// (CHAM_PLANE): the frame's size, the part of the buffer shown and where it
// goes in the frame; the rest is black.
struct PlaneGeom {
    bool set = false;
    int32_t frame_w = 0, frame_h = 0;
    ARect src{}, dst{};
};
PlaneGeom g_next_plane;

// The producer's cursor plane (CHAM_CURSOR): a layer of its own over the
// frame, so the pointer moves without a new frame. Its image is copied into
// a small pool of ours, as frames are (the producer reuses its buffer after
// the next page flip), and only when it changes. A buffer stays held while
// it is shown or queued in Android, so the pool has room beyond those.
constexpr int kCursorPoolSize = 6; // as kPoolSize: shown + up to two waiting in Android + being released + new
ASurfaceControl *g_cursor_sc = nullptr;
struct CursorState {
    uint32_t id = CHAM_CURSOR_HIDE;
    int32_t x = 0, y = 0;
    uint64_t rect = 0;
    int fence = -1;
};
CursorState g_cursor;           // as the producer last said; CHAM_CURSOR_NEW kept until copied
bool g_cursor_dirty = false;    // ...and not shown yet
PoolBuf g_cursor_pool[kCursorPoolSize];
int64_t g_cursor_shown = -1;    // pool index on g_cursor_sc

// libandroid.so functions newer than minSdk 29, or null.
template <class Fn>
Fn android_sym(const char *name)
{
    void *lib = dlopen("libandroid.so", RTLD_NOW | RTLD_NOLOAD);
    return lib ? (Fn)dlsym(lib, name) : nullptr;
}

// API 31: with back pressure SurfaceFlinger keeps every buffer we queue
// (presents each in turn) instead of dropping one that arrives before the
// previous was latched. The producer may queue its next frame early.
using SetBackPressureFn = void (*)(ASurfaceTransaction *, ASurfaceControl *, bool);
SetBackPressureFn set_back_pressure()
{
    static SetBackPressureFn fn = android_sym<SetBackPressureFn>("ASurfaceTransaction_setEnableBackPressure");
    return fn;
}

// API 30.
using SetFrameRateFn = void (*)(ASurfaceTransaction *, ASurfaceControl *, float, int8_t);
SetFrameRateFn set_frame_rate()
{
    static SetFrameRateFn fn = android_sym<SetFrameRateFn>("ASurfaceTransaction_setFrameRate");
    return fn;
}

// API 31: fires when SurfaceFlinger latches the transaction - the analogue of
// a KMS page-flip event. OnComplete only fires after the frame was presented
// (one vsync later), which halves the frame rate of a one-flip-in-flight
// producer.
using OnCommitFn = void (*)(void *context, ASurfaceTransactionStats *stats);
using SetOnCommitFn = void (*)(ASurfaceTransaction *, void *, OnCommitFn);
SetOnCommitFn set_on_commit()
{
    static SetOnCommitFn fn = android_sym<SetOnCommitFn>("ASurfaceTransaction_setOnCommit");
    return fn;
}

// To connection `gen` only (0: the current one), if it is still there.
void send_msg(uint32_t type, uint32_t id, uint64_t a, uint64_t b, int fd = -1, uint64_t gen = 0)
{
    std::lock_guard<std::mutex> lock(g_send_lock);
    if (g_client < 0 || (gen && gen != g_client_gen))
        return;
    cham_msg msg{type, id, a, b};
    int rc = cham_send(g_client, &msg, fd);
    if (rc < 0)
        LOGE("send type %u failed: %s", type, strerror(-rc));
}

// Input to the producer, in the order it came. The keyboard's keys go at
// most one a millisecond, as a real keyboard's do: a keyboard that types a
// paste as keys sends hundreds at once, which would overflow the 64 events a
// reader's queue holds on the Linux side and lose keys. A key that comes
// sooner, and everything after it, waits in a queue that one thread sends;
// the rest goes out at once from the caller, which never sleeps.
constexpr uint64_t kKeyGapNs = 1000000;
constexpr size_t kInputQueueMax = 16384;
struct InputMsg {
    uint32_t kind;
    uint64_t a, b;
};
// Never destroyed: the sending thread may still wait on them when the
// process exits.
std::mutex &g_in_lock = *new std::mutex;  // before g_send_lock; held while sending input, for the order
std::condition_variable &g_in_cv = *new std::condition_variable;
std::deque<InputMsg> &g_in_queue = *new std::deque<InputMsg>;
uint64_t g_in_last_key;  // when the last key went out (CLOCK_MONOTONIC ns)

int64_t mono_ns();  // CLOCK_MONOTONIC, below

// With g_in_lock held.
void send_input_now(const InputMsg &m, uint64_t now)
{
    if (m.kind == CHAM_INPUT_KEY)
        g_in_last_key = now;
    send_msg(CHAM_INPUT, m.kind, m.a, m.b);
}

void input_sender()
{
    std::unique_lock<std::mutex> lock(g_in_lock);
    for (;;) {
        g_in_cv.wait(lock, [] { return !g_in_queue.empty(); });
        uint64_t now = (uint64_t)mono_ns();
        if (g_in_queue.front().kind == CHAM_INPUT_KEY && now - g_in_last_key < kKeyGapNs) {
            uint64_t wait = kKeyGapNs - (now - g_in_last_key);
            lock.unlock();
            timespec ts{0, (long)wait};
            while (nanosleep(&ts, &ts) != 0 && errno == EINTR) {
            }
            lock.lock();
            now = (uint64_t)mono_ns();
        }
        InputMsg m = g_in_queue.front();
        g_in_queue.pop_front();
        send_input_now(m, now);
        g_in_cv.notify_all();  // a caller waiting for room
    }
}

void send_input(uint32_t kind, uint64_t a, uint64_t b)
{
    InputMsg m{kind, a, b};
    std::unique_lock<std::mutex> lock(g_in_lock);
    uint64_t now = (uint64_t)mono_ns();
    if (g_in_queue.empty() && (kind != CHAM_INPUT_KEY || now - g_in_last_key >= kKeyGapNs)) {
        send_input_now(m, now);
        return;
    }
    static std::once_flag started;
    std::call_once(started, [] { std::thread(input_sender).detach(); });
    g_in_cv.wait(lock, [] { return g_in_queue.size() < kInputQueueMax; });
    g_in_queue.push_back(m);
    g_in_cv.notify_all();
}

// The same, for code holding g_lock.
void send_locked(uint32_t type, uint32_t id, uint64_t a, uint64_t b, int fd = -1)
{
    send_msg(type, id, a, b, fd);
}

void send_config_locked()
{
    uint64_t size = (uint64_t)(uint32_t)g_width | ((uint64_t)(uint32_t)g_height << 32);
    if (!g_sc)
        size = 0;
    // The cursor plane only with a layer to show it on.
    uint32_t flags = (set_back_pressure() ? CHAM_CONFIG_BACK_PRESSURE : 0) | (g_cursor_sc ? CHAM_CONFIG_CURSOR : 0) |
                     CHAM_CONFIG_PLANE;
    if (size && g_window_width > 0 && g_window_height > 0)
        send_locked(CHAM_WINDOW, 0,
                    (uint64_t)(uint32_t)g_window_width | ((uint64_t)(uint32_t)g_window_height << 32), 0);
    send_locked(CHAM_CONFIG, flags, size, (uint64_t)g_refresh_mhz);
}

struct FrameCtx {
    uint64_t gen;
    ASurfaceControl *sc;  // compared by address only, never dereferenced
    uint32_t id;
    int64_t prev;
    uint64_t frame;
    bool frame_done_on_commit;
    std::atomic<int> refs;  // one per registered callback
    bool copy = false;       // id/prev are pool indices
    uint64_t serial = 0;     // pool serial of `prev`
    int64_t cursor_prev = -1;   // the cursor pool buffer this transaction replaced
    uint64_t cursor_serial = 0; // ...its serial
};

void unref(FrameCtx *ctx)
{
    if (ctx->refs.fetch_sub(1) == 1)
        delete ctx;
}

void on_commit(void *context, ASurfaceTransactionStats *stats)
{
    auto *ctx = static_cast<FrameCtx *>(context);
    int64_t latch = ASurfaceTransactionStats_getLatchTime(stats);
    send_msg(CHAM_FRAME_DONE, 0, ctx->frame, (uint64_t)latch, -1, ctx->gen);  // the page flip's analogue: no waiting
    unref(ctx);
}

void on_complete(void *context, ASurfaceTransactionStats *stats)
{
    auto *ctx = static_cast<FrameCtx *>(context);

    int release_fence = -1;
    ASurfaceControl **controls = nullptr;
    size_t count = 0;
    int cursor_fence = -1;
    ASurfaceTransactionStats_getASurfaceControls(stats, &controls, &count);
    for (size_t i = 0; i < count; i++) {
        if (controls[i] == ctx->sc && release_fence < 0)
            release_fence = ASurfaceTransactionStats_getPreviousReleaseFenceFd(stats, controls[i]);
        else if (ctx->cursor_prev >= 0 && controls[i] != ctx->sc && cursor_fence < 0)
            cursor_fence = ASurfaceTransactionStats_getPreviousReleaseFenceFd(stats, controls[i]);
    }
    ASurfaceTransactionStats_releaseASurfaceControls(controls);
    int64_t latch = ASurfaceTransactionStats_getLatchTime(stats);

    if (ctx->copy) {
        std::lock_guard<std::mutex> lock(g_lock);
        // ...and the cursor image it replaced.
        if (ctx->cursor_prev >= 0 && g_cursor_pool[ctx->cursor_prev].serial == ctx->cursor_serial) {
            PoolBuf &p = g_cursor_pool[ctx->cursor_prev];
            p.held = false;
            if (p.release_fence >= 0)
                close(p.release_fence);
            p.release_fence = cursor_fence;
            cursor_fence = -1;
        }
        // The pool buffer this frame replaced is ours again once the fence signals.
        if (ctx->prev >= 0 && ctx->prev != ctx->id && g_pool[ctx->prev].serial == ctx->serial) {
            PoolBuf &p = g_pool[ctx->prev];
            p.held = false;
            if (p.release_fence >= 0)
                close(p.release_fence);
            p.release_fence = release_fence;
            release_fence = -1;
        }
        if (ctx->gen == g_client_gen && !ctx->frame_done_on_commit)
            send_locked(CHAM_FRAME_DONE, 0, ctx->frame, (uint64_t)latch);
    } else {
        std::lock_guard<std::mutex> lock(g_lock);
        if (ctx->gen == g_client_gen) {
            // The buffer this frame replaced is free once release_fence signals.
            if (ctx->prev >= 0 && ctx->prev != ctx->id)
                send_locked(CHAM_RELEASE, (uint32_t)ctx->prev, 0, 0, release_fence);
            if (!ctx->frame_done_on_commit)
                send_locked(CHAM_FRAME_DONE, 0, ctx->frame, (uint64_t)latch);
        }
    }
    if (release_fence >= 0)
        close(release_fence);
    if (cursor_fence >= 0)
        close(cursor_fence);
    // It signals as the display starts showing the frame: the producer's
    // vblank ticks follow these vsyncs.
    int present_fence = ASurfaceTransactionStats_getPresentFenceFd(stats);
    if (present_fence >= 0) {
        send_msg(CHAM_PRESENTED, 0, ctx->frame, 0, present_fence, ctx->gen);
        close(present_fence);
    }
    unref(ctx);
}

// Activity counters, logged every 5 s (logcat -s Chameleon).
struct {
    unsigned presents, shown, copied, skipped;
    int64_t since;
    bool sample;          // read back the next copied frame's centre pixel
    uint8_t pixel[4];     // ...last result
    bool have_pixel;
} g_stats;

int64_t mono_ns()
{
    timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000000 + ts.tv_nsec;
}

void stats_log_locked()
{
    int64_t now = mono_ns();
    if (!g_stats.since)
        g_stats.since = now;
    if (now - g_stats.since < 5000000000)
        return;
    char pixel[48] = "";
    if (g_stats.have_pixel)
        snprintf(pixel, sizeof pixel, "; centre pixel %u,%u,%u", g_stats.pixel[0], g_stats.pixel[1], g_stats.pixel[2]);
    LOGI("last 5 s: %u presents, %u shown (%u via copy), %u skipped (no surface/buffer or copy failed); surface %dx%d%s",
         g_stats.presents, g_stats.shown, g_stats.copied, g_stats.skipped, g_width, g_height, pixel);
    g_stats = {};
    g_stats.since = now;
    g_stats.sample = true;
}

// A frame that can't be shown: hand the buffer straight back and keep the
// producer's clock running. Takes ownership of fence.
void skip_frame_locked(uint32_t id, uint64_t frame, int fence)
{
    g_stats.skipped++;
    if (fence >= 0)
        close(fence);
    send_locked(CHAM_RELEASE, id, 0, 0);
    send_locked(CHAM_FRAME_DONE, 0, frame, 0);
}

// Our preferred frame rate goes with the next transaction after it changed.
void apply_frame_rate_vote_locked(ASurfaceTransaction *txn)
{
    if (g_vote_dirty && g_frame_rate_vote > 0 && set_frame_rate()) {
        set_frame_rate()(txn, g_sc, g_frame_rate_vote, 0 /* COMPATIBILITY_DEFAULT */);
        g_vote_dirty = false;
    }
}

// ---- placement ----

// Where a bw x bh frame goes on the sw x sh surface. The KWin shim switches
// KWin to the surface's size, but its modes are 8-pixel aligned in width, so
// a frame up to 7 pixels bigger is cropped at the right/bottom and shown 1:1
// (sharp). Any other size (a mode picked by hand, or the moment before KWin
// follows a rotation) is scaled to fit, keeping its aspect ratio.
struct Placement {
    ARect src, dst;
    bool exact;   // 1:1, no filtering
    bool covers;  // dst is the whole surface
};

Placement place(int bw, int bh, int sw, int sh)
{
    Placement p{{0, 0, bw, bh}, {0, 0, sw, sh}, false, true};
    if (bw >= sw && bh >= sh && bw - sw < 8 && bh - sh < 8) {
        p.src = ARect{0, 0, sw, sh};
        p.exact = true;
        return p;
    }
    if (bw <= 0 || bh <= 0 || sw <= 0 || sh <= 0)
        return p;
    // Same aspect ratio (within a pixel): fill the surface.
    int64_t fit_w = (int64_t)bw * sh / bh;
    if (std::llabs(fit_w - sw) <= 1)
        return p;
    int dw = sw, dh = sh;
    if (fit_w < sw)
        dw = (int)fit_w;
    else
        dh = (int)((int64_t)bh * sw / bw);
    int x = (sw - dw) / 2, y = (sh - dh) / 2;
    p.dst = ARect{x, y, x + dw, y + dh};
    p.covers = false;
    return p;
}

// ---- copy mode (runs on the server thread, which owns the GL context) ----

EGLDisplay g_dpy = EGL_NO_DISPLAY;
EGLContext g_ctx = EGL_NO_CONTEXT;
PFNEGLCREATESYNCKHRPROC p_eglCreateSyncKHR;
PFNEGLDESTROYSYNCKHRPROC p_eglDestroySyncKHR;
PFNEGLWAITSYNCKHRPROC p_eglWaitSyncKHR;
PFNEGLDUPNATIVEFENCEFDANDROIDPROC p_eglDupNativeFenceFDANDROID;

bool gl_init()
{
    if (g_ctx != EGL_NO_CONTEXT)
        return true;
    g_dpy = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (!eglInitialize(g_dpy, nullptr, nullptr))
        return false;
    eglBindAPI(EGL_OPENGL_ES_API);
    const EGLint attribs[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    g_ctx = eglCreateContext(g_dpy, EGL_NO_CONFIG_KHR, EGL_NO_CONTEXT, attribs);
    if (g_ctx == EGL_NO_CONTEXT || !eglMakeCurrent(g_dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, g_ctx)) {
        LOGE("copy mode: cannot create a GLES 3 context (0x%x)", eglGetError());
        g_ctx = EGL_NO_CONTEXT;
        return false;
    }
    p_eglCreateSyncKHR = (PFNEGLCREATESYNCKHRPROC)eglGetProcAddress("eglCreateSyncKHR");
    p_eglDestroySyncKHR = (PFNEGLDESTROYSYNCKHRPROC)eglGetProcAddress("eglDestroySyncKHR");
    p_eglWaitSyncKHR = (PFNEGLWAITSYNCKHRPROC)eglGetProcAddress("eglWaitSyncKHR");
    p_eglDupNativeFenceFDANDROID =
        (PFNEGLDUPNATIVEFENCEFDANDROIDPROC)eglGetProcAddress("eglDupNativeFenceFDANDROID");
    if (!p_eglCreateSyncKHR || !p_eglDestroySyncKHR || !p_eglWaitSyncKHR || !p_eglDupNativeFenceFDANDROID) {
        LOGE("copy mode: the driver has no native fence sync");
        eglMakeCurrent(g_dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        eglDestroyContext(g_dpy, g_ctx);
        g_ctx = EGL_NO_CONTEXT;
        return false;
    }
    LOGI("copy mode: GL %s", (const char *)glGetString(GL_RENDERER));
    return true;
}

// Waits on the CPU for a sync_file, for a driver that can't make the GPU wait
// for one. Takes ownership of fd.
void cpu_wait(int fd)
{
    struct pollfd p = {fd, POLLIN, 0};
    int r;
    do
        r = poll(&p, 1, 1000);
    while (r < 0 && errno == EINTR);
    static std::atomic<bool> said;
    if (r == 0 && !said.exchange(true))
        LOGE("copy mode: a fence didn't signal within 1 s; going on without it");
    close(fd);
}

// Makes the GPU (not the CPU) wait for a sync_file. Takes ownership of fd.
// A driver without native fence sync can't, and then the CPU waits: copying a
// buffer that is still being drawn, or one SurfaceFlinger still shows, would
// put half-drawn frames on the screen.
void gpu_wait(int fd)
{
    if (fd < 0)
        return;
    static std::atomic<bool> no_gpu_wait;
    if (no_gpu_wait) {
        cpu_wait(fd);
        return;
    }
    const EGLint attribs[] = {EGL_SYNC_NATIVE_FENCE_FD_ANDROID, fd, EGL_NONE};
    EGLSyncKHR sync = p_eglCreateSyncKHR(g_dpy, EGL_SYNC_NATIVE_FENCE_ANDROID, attribs);
    if (sync == EGL_NO_SYNC_KHR) {
        // The fd is still ours: EGL takes it only when the sync is made.
        if (!no_gpu_wait.exchange(true))
            LOGE("copy mode: the GPU can't wait for fences (EGL error 0x%x); the CPU waits for them",
                 eglGetError());
        cpu_wait(fd);
        return;
    }
    p_eglWaitSyncKHR(g_dpy, sync, 0);
    p_eglDestroySyncKHR(g_dpy, sync);  // EGL owns and closes fd
}

int gpu_fence()
{
    const EGLint attribs[] = {EGL_NONE};
    EGLSyncKHR sync = p_eglCreateSyncKHR(g_dpy, EGL_SYNC_NATIVE_FENCE_ANDROID, attribs);
    glFlush();
    int fd = sync != EGL_NO_SYNC_KHR ? p_eglDupNativeFenceFDANDROID(g_dpy, sync) : -1;
    if (sync != EGL_NO_SYNC_KHR)
        p_eglDestroySyncKHR(g_dpy, sync);
    if (fd < 0)
        glFinish();  // no fence available: make the copy synchronous instead
    return fd;
}

bool wrap_ahb(AHardwareBuffer *ahb, EGLImageKHR *image, GLuint *tex, GLuint *fbo)
{
    const EGLint attribs[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
    *image = eglCreateImageKHR(g_dpy, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID,
                               eglGetNativeClientBufferANDROID(ahb), attribs);
    if (*image == EGL_NO_IMAGE_KHR)
        return false;
    glGenTextures(1, tex);
    glBindTexture(GL_TEXTURE_2D, *tex);
    glEGLImageTargetTexture2DOES(GL_TEXTURE_2D, (GLeglImageOES)*image);
    glGenFramebuffers(1, fbo);
    glBindFramebuffer(GL_FRAMEBUFFER, *fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, *tex, 0);
    bool ok = glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE;
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    return ok;
}

void unwrap(EGLImageKHR *image, GLuint *tex, GLuint *fbo)
{
    if (g_ctx == EGL_NO_CONTEXT)
        return;
    if (*fbo)
        glDeleteFramebuffers(1, fbo);
    if (*tex)
        glDeleteTextures(1, tex);
    if (*image != EGL_NO_IMAGE_KHR)
        eglDestroyImageKHR(g_dpy, *image);
    *image = EGL_NO_IMAGE_KHR;
    *tex = *fbo = 0;
}

void pool_free_locked(PoolBuf &p)
{
    unwrap(&p.image, &p.tex, &p.fbo);
    if (p.ahb)
        AHardwareBuffer_release(p.ahb);  // SurfaceFlinger keeps its own reference
    if (p.release_fence >= 0)
        close(p.release_fence);
    p = PoolBuf{};
}

// Returns an index of `pool` we may draw into at w x h in `format`, or -1.
int pool_acquire_in(PoolBuf *pool, int n, int32_t w, int32_t h, uint32_t format)
{
    int empty = -1, stale = -1;
    for (int i = 0; i < n; i++) {
        PoolBuf &p = pool[i];
        if (!p.ahb) {
            if (empty < 0)
                empty = i;
        } else if (!p.held) {
            if (p.width == w && p.height == h)
                return i;
            if (stale < 0)
                stale = i;
        }
    }
    int i = empty >= 0 ? empty : stale;
    if (i < 0)
        return -1;
    pool_free_locked(pool[i]);
    PoolBuf &p = pool[i];
    AHardwareBuffer_Desc desc{};
    desc.width = (uint32_t)w;
    desc.height = (uint32_t)h;
    desc.layers = 1;
    desc.format = format;
    desc.usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT |
                 AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY;
    if (AHardwareBuffer_allocate(&desc, &p.ahb) != 0 || !wrap_ahb(p.ahb, &p.image, &p.tex, &p.fbo)) {
        LOGE("copy mode: cannot allocate a %dx%d pool buffer", w, h);
        pool_free_locked(p);
        return -1;
    }
    p.width = w;
    p.height = h;
    p.serial = ++g_pool_serial;
    return i;
}

// A frame buffer at the current surface size.
int pool_acquire_locked()
{
    return pool_acquire_in(g_pool, kPoolSize, g_width, g_height, AHARDWAREBUFFER_FORMAT_R8G8B8X8_UNORM);
}

// Puts the producer's cursor plane as it last said on g_cursor_sc in `txn`
// (copying its image if it changed): where it is in the frame, placed and
// clipped like the frame on the surface.
void apply_cursor_locked(ASurfaceTransaction *txn, FrameCtx *ctx)
{
    if (!g_cursor_dirty || !g_cursor_sc)
        return;
    g_cursor_dirty = false;
    CursorState &c = g_cursor;
    int fence = c.fence;
    c.fence = -1;
    uint32_t slot = c.id & ~CHAM_CURSOR_NEW;
    Buffer *buf = c.id != CHAM_CURSOR_HIDE && slot < kMaxBuffers && g_buffers[slot].ahb ? &g_buffers[slot] : nullptr;
    // Where it goes: the frame's pixels x0..x1, y0..y1 (the part on the frame).
    int32_t w = (int32_t)CHAM_CURSOR_RECT_W(c.rect), h = (int32_t)CHAM_CURSOR_RECT_H(c.rect);
    Placement pl = place(g_frame_width, g_frame_height, g_width, g_height);
    int64_t x0 = std::max<int64_t>(c.x, pl.src.left), y0 = std::max<int64_t>(c.y, pl.src.top);
    int64_t x1 = std::min<int64_t>((int64_t)c.x + w, pl.src.right), y1 = std::min<int64_t>((int64_t)c.y + h, pl.src.bottom);
    bool need_copy = (c.id & CHAM_CURSOR_NEW) || g_cursor_shown < 0;
    if (c.id == CHAM_CURSOR_HIDE || (need_copy && !buf && g_cursor_shown < 0) || x0 >= x1 || y0 >= y1 ||
        pl.src.right <= pl.src.left || pl.src.bottom <= pl.src.top) {
        if (fence >= 0)
            close(fence);
        ASurfaceTransaction_setVisibility(txn, g_cursor_sc, ASURFACE_TRANSACTION_VISIBILITY_HIDE);
        return;
    }
    int pi = need_copy && buf ? pool_acquire_in(g_cursor_pool, kCursorPoolSize, buf->width, buf->height,
                                                AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM)
                              : -1;
    if (pi >= 0 && !buf->fbo && !wrap_ahb(buf->ahb, &buf->image, &buf->tex, &buf->fbo))
        pi = -1;
    if (pi >= 0) {
        PoolBuf &p = g_cursor_pool[pi];
        gpu_wait(p.release_fence);  // SurfaceFlinger is done with it
        p.release_fence = -1;
        gpu_wait(fence);            // the producer finished drawing the cursor
        glBindFramebuffer(GL_READ_FRAMEBUFFER, buf->fbo);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, p.fbo);
        glBlitFramebuffer(0, 0, buf->width, buf->height, 0, 0, p.width, p.height, GL_COLOR_BUFFER_BIT, GL_NEAREST);
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        int blit_fence = gpu_fence();
        send_locked(CHAM_RELEASE, slot, 0, 0, blit_fence);  // the producer's buffer is free once copied
        ASurfaceTransaction_setBuffer(txn, g_cursor_sc, p.ahb, blit_fence);  // takes ownership
        ctx->cursor_prev = g_cursor_shown;
        ctx->cursor_serial = g_cursor_shown >= 0 ? g_cursor_pool[g_cursor_shown].serial : 0;
        p.held = true;
        g_cursor_shown = pi;
        c.id &= ~CHAM_CURSOR_NEW;
    } else if (need_copy) {
        // No buffer to copy into yet (all held by Android) or the copy
        // failed: the image shown so far stays, at the new place, and the new
        // one is copied with a later present.
        c.fence = fence;
        g_cursor_dirty = true;
        if (g_cursor_shown < 0) { /* none shown yet */
            ASurfaceTransaction_setVisibility(txn, g_cursor_sc, ASURFACE_TRANSACTION_VISIBILITY_HIDE);
            return;
        }
    } else if (fence >= 0) {
        close(fence);
    }
    // The frame's pixels to the surface's, as the frame is placed.
    auto sx = [&](int64_t v) {
        return (int32_t)(pl.dst.left + (v - pl.src.left) * (pl.dst.right - pl.dst.left) / (pl.src.right - pl.src.left));
    };
    auto sy = [&](int64_t v) {
        return (int32_t)(pl.dst.top + (v - pl.src.top) * (pl.dst.bottom - pl.dst.top) / (pl.src.bottom - pl.src.top));
    };
    int32_t bx = (int32_t)CHAM_CURSOR_RECT_X(c.rect) + (int32_t)(x0 - c.x);
    int32_t by = (int32_t)CHAM_CURSOR_RECT_Y(c.rect) + (int32_t)(y0 - c.y);
    ARect src{bx, by, bx + (int32_t)(x1 - x0), by + (int32_t)(y1 - y0)};
    ARect dst{sx(x0), sy(y0), sx(x1), sy(y1)};
    const PoolBuf &shown = g_cursor_pool[g_cursor_shown];
    if (src.right > shown.width || src.bottom > shown.height || dst.right <= dst.left || dst.bottom <= dst.top) {
        // an older image, smaller than the producer's new one; or nothing
        // left of it on a frame shown smaller (an empty destination would
        // mean "unscaled" to Android)
        ASurfaceTransaction_setVisibility(txn, g_cursor_sc, ASURFACE_TRANSACTION_VISIBILITY_HIDE);
        return;
    }
    ASurfaceTransaction_setGeometry(txn, g_cursor_sc, src, dst, ANATIVEWINDOW_TRANSFORM_IDENTITY);
    ASurfaceTransaction_setBufferTransparency(txn, g_cursor_sc, ASURFACE_TRANSACTION_TRANSPARENCY_TRANSLUCENT);
    ASurfaceTransaction_setVisibility(txn, g_cursor_sc, ASURFACE_TRANSACTION_VISIBILITY_SHOW);
}

void present_copy_locked(uint32_t id, uint64_t frame, int fence, Buffer *buf, const PlaneGeom *pg)
{
    int pi = gl_init() ? pool_acquire_locked() : -1;
    if (pi < 0 || (!buf->fbo && !wrap_ahb(buf->ahb, &buf->image, &buf->tex, &buf->fbo))) {
        // Can't copy: skip the frame but keep the producer's clock running.
        skip_frame_locked(id, frame, fence);
        return;
    }
    PoolBuf &p = g_pool[pi];
    g_stats.shown++;
    g_stats.copied++;
    int frame_width = pg ? pg->frame_w : buf->width, frame_height = pg ? pg->frame_h : buf->height;
    if (frame_width != g_frame_width || frame_height != g_frame_height)
        g_cursor_dirty = true;  // placed and clipped against the frame: again for this one
    g_frame_width = frame_width;
    g_frame_height = frame_height;
    gpu_wait(p.release_fence);  // SurfaceFlinger finished scanning it out
    p.release_fence = -1;
    gpu_wait(fence);            // the producer finished rendering

    // Row 0 is the top in both buffers, so GL's y runs downwards here and
    // the ARects apply as they are.
    Placement pl = place(g_frame_width, g_frame_height, p.width, p.height);
    glBindFramebuffer(GL_READ_FRAMEBUFFER, buf->fbo);
    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, p.fbo);
    if (!pl.covers || pg) {
        glClearColor(0, 0, 0, 1);
        glClear(GL_COLOR_BUFFER_BIT);
    }
    if (!pg) {
        glBlitFramebuffer(pl.src.left, pl.src.top, pl.src.right, pl.src.bottom, pl.dst.left, pl.dst.top,
                          pl.dst.right, pl.dst.bottom, GL_COLOR_BUFFER_BIT, pl.exact ? GL_NEAREST : GL_LINEAR);
    } else if (pg->dst.right > pg->dst.left && pg->dst.bottom > pg->dst.top && pl.src.right > pl.src.left &&
               pl.src.bottom > pl.src.top && pg->src.right > pg->src.left && pg->src.bottom > pg->src.top &&
               pg->src.right <= buf->width && pg->src.bottom <= buf->height) {
        // Its place in the frame, as the frame is placed on our buffer (GL
        // drops what falls outside it).
        auto bx = [&](int64_t v) {
            return (GLint)(pl.dst.left + (v - pl.src.left) * (pl.dst.right - pl.dst.left) / (pl.src.right - pl.src.left));
        };
        auto by = [&](int64_t v) {
            return (GLint)(pl.dst.top + (v - pl.src.top) * (pl.dst.bottom - pl.dst.top) / (pl.src.bottom - pl.src.top));
        };
        GLint x0 = bx(pg->dst.left), y0 = by(pg->dst.top), x1 = bx(pg->dst.right), y1 = by(pg->dst.bottom);
        bool same = pg->src.right - pg->src.left == x1 - x0 && pg->src.bottom - pg->src.top == y1 - y0;
        glBlitFramebuffer(pg->src.left, pg->src.top, pg->src.right, pg->src.bottom, x0, y0, x1, y1,
                          GL_COLOR_BUFFER_BIT, same ? GL_NEAREST : GL_LINEAR);
    }
    if (g_stats.sample) {
        // Once per stats period: is the copied frame actually non-black?
        glBindFramebuffer(GL_READ_FRAMEBUFFER, p.fbo);
        glReadPixels(p.width / 2, p.height / 2, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, g_stats.pixel);
        g_stats.have_pixel = true;
        g_stats.sample = false;
    }
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    int blit_fence = gpu_fence();

    // The producer's buffer is free as soon as the copy has read it.
    send_locked(CHAM_RELEASE, id, 0, 0, blit_fence);

    ASurfaceTransaction *txn = ASurfaceTransaction_create();
    ASurfaceTransaction_setBuffer(txn, g_sc, p.ahb, blit_fence);  // takes ownership
    if (set_back_pressure())
        set_back_pressure()(txn, g_sc, true);
    ARect src{0, 0, p.width, p.height};
    ARect dst{0, 0, g_width, g_height};
    ASurfaceTransaction_setGeometry(txn, g_sc, src, dst, ANATIVEWINDOW_TRANSFORM_IDENTITY);
    ASurfaceTransaction_setBufferTransparency(txn, g_sc, ASURFACE_TRANSACTION_TRANSPARENCY_OPAQUE);
    ASurfaceTransaction_setVisibility(txn, g_sc, ASURFACE_TRANSACTION_VISIBILITY_SHOW);
    apply_frame_rate_vote_locked(txn);
    p.held = true;
    bool commit = set_on_commit() != nullptr;
    int64_t prev = g_pool_displayed;
    uint64_t prev_serial = prev >= 0 ? g_pool[prev].serial : 0;
    auto *ctx = new FrameCtx{g_client_gen, g_sc, (uint32_t)pi, prev, frame, commit, {commit ? 2 : 1}, true, prev_serial};
    g_pool_displayed = pi;
    apply_cursor_locked(txn, ctx);  // in the same transaction: the pointer moves with the frame
    if (commit)
        set_on_commit()(txn, ctx, on_commit);
    ASurfaceTransaction_setOnComplete(txn, ctx, on_complete);
    ASurfaceTransaction_apply(txn);
    ASurfaceTransaction_delete(txn);
    // Copied and handed over: like a display that took the frame, the
    // producer may complete its page flip now (FRAME_DONE follows at the latch).
    send_locked(CHAM_FRAME_QUEUED, 0, frame, (uint64_t)mono_ns());
}

// Puts the last KWin frame back on a new surface (see g_pool_last).
void reshow_last_locked()
{
    if (!g_sc || !g_copy_mode || g_client < 0 || g_pool_displayed >= 0 || g_pool_last < 0 ||
        g_pool_last_gen != g_client_gen || g_width <= 0 || g_height <= 0)
        return;
    PoolBuf &p = g_pool[g_pool_last];
    int64_t idx = g_pool_last;
    g_pool_last = -1;
    if (!p.ahb || p.held || p.serial != g_pool_last_serial)
        return;
    ASurfaceTransaction *txn = ASurfaceTransaction_create();
    ASurfaceTransaction_setBuffer(txn, g_sc, p.ahb, p.release_fence);  // takes ownership
    p.release_fence = -1;
    Placement pl = place(p.width, p.height, g_width, g_height);
    ASurfaceTransaction_setGeometry(txn, g_sc, pl.src, pl.dst, ANATIVEWINDOW_TRANSFORM_IDENTITY);
    ASurfaceTransaction_setBufferTransparency(txn, g_sc, ASURFACE_TRANSACTION_TRANSPARENCY_OPAQUE);
    ASurfaceTransaction_setVisibility(txn, g_sc, ASURFACE_TRANSACTION_VISIBILITY_SHOW);
    p.held = true;
    g_pool_displayed = idx;
    // No producer frame behind it: a generation that never matches, so no
    // FRAME_DONE goes out.
    auto *ctx = new FrameCtx{UINT64_MAX, g_sc, (uint32_t)idx, -1, 0, false, {1}, true, 0};
    ASurfaceTransaction_setOnComplete(txn, ctx, on_complete);
    ASurfaceTransaction_apply(txn);
    ASurfaceTransaction_delete(txn);
    LOGI("showing the last frame again until KWin draws a new one");
}

// PRESENT(CHAM_PRESENT_UNCHANGED): only the cursor changed. The frame on
// screen stays; the cursor's change still completes like a page flip.
void present_unchanged_locked(uint64_t frame, int fence)
{
    if (fence >= 0)
        close(fence);
    if (!g_copy_mode || !g_sc || g_pool_displayed < 0 || !gl_init()) {
        skip_frame_locked(CHAM_PRESENT_UNCHANGED, frame, -1);
        return;
    }
    ASurfaceTransaction *txn = ASurfaceTransaction_create();
    // The frame's layer is part of it, so the transaction's callbacks report
    // its latch even if the cursor didn't change after all.
    ASurfaceTransaction_setVisibility(txn, g_sc, ASURFACE_TRANSACTION_VISIBILITY_SHOW);
    bool commit = set_on_commit() != nullptr;
    auto *ctx = new FrameCtx{g_client_gen, g_sc, (uint32_t)g_pool_displayed, -1, frame, commit, {commit ? 2 : 1}, true, 0};
    apply_cursor_locked(txn, ctx);
    if (commit)
        set_on_commit()(txn, ctx, on_commit);
    ASurfaceTransaction_setOnComplete(txn, ctx, on_complete);
    ASurfaceTransaction_apply(txn);
    ASurfaceTransaction_delete(txn);
    send_locked(CHAM_FRAME_QUEUED, 0, frame, (uint64_t)mono_ns());
}

void present(uint32_t id, uint64_t frame, int fence)
{
    std::lock_guard<std::mutex> lock(g_lock);
    g_stats.presents++;
    stats_log_locked();
    PlaneGeom plane = g_next_plane;  // for this frame only
    g_next_plane = PlaneGeom{};
    if (id == CHAM_PRESENT_UNCHANGED) {
        present_unchanged_locked(frame, fence);
        return;
    }
    Buffer *buf = id < kMaxBuffers ? &g_buffers[id] : nullptr;
    if (!g_sc || !buf || !buf->ahb) {
        // Nothing to show on: hand the buffer straight back.
        skip_frame_locked(id, frame, fence);
        return;
    }
    if (g_copy_mode) {
        present_copy_locked(id, frame, fence, buf, plane.set ? &plane : nullptr);
        return;
    }
    g_stats.shown++;

    ASurfaceTransaction *txn = ASurfaceTransaction_create();
    // Takes ownership of the fence; SurfaceFlinger waits on it, not us.
    ASurfaceTransaction_setBuffer(txn, g_sc, buf->ahb, fence);
    Placement pl = place(buf->width, buf->height, g_width, g_height);
    ASurfaceTransaction_setGeometry(txn, g_sc, pl.src, pl.dst, ANATIVEWINDOW_TRANSFORM_IDENTITY);
    ASurfaceTransaction_setBufferTransparency(txn, g_sc, ASURFACE_TRANSACTION_TRANSPARENCY_OPAQUE);
    ASurfaceTransaction_setVisibility(txn, g_sc, ASURFACE_TRANSACTION_VISIBILITY_SHOW);
    apply_frame_rate_vote_locked(txn);
    bool commit = set_on_commit() != nullptr;
    auto *ctx = new FrameCtx{g_client_gen, g_sc, id, g_displayed, frame, commit, {commit ? 2 : 1}};
    g_displayed = id;
    if (commit)
        set_on_commit()(txn, ctx, on_commit);
    ASurfaceTransaction_setOnComplete(txn, ctx, on_complete);
    ASurfaceTransaction_apply(txn);
    ASurfaceTransaction_delete(txn);
}

void add_buffer(uint32_t id, AHardwareBuffer *ahb)
{
    std::lock_guard<std::mutex> lock(g_lock);
    if (id >= kMaxBuffers) {
        AHardwareBuffer_release(ahb);
        return;
    }
    if (g_buffers[id].ahb) {
        unwrap(&g_buffers[id].image, &g_buffers[id].tex, &g_buffers[id].fbo);
        AHardwareBuffer_release(g_buffers[id].ahb);
    }
    AHardwareBuffer_Desc desc{};
    AHardwareBuffer_describe(ahb, &desc);
    g_buffers[id] = Buffer{};
    g_buffers[id].ahb = ahb;
    g_buffers[id].width = (int32_t)desc.width;
    g_buffers[id].height = (int32_t)desc.height;
    LOGI("buffer %u: %ux%u format %u", id, desc.width, desc.height, desc.format);
}

void remove_buffer_locked(uint32_t id)
{
    if (id < kMaxBuffers && g_buffers[id].ahb) {
        unwrap(&g_buffers[id].image, &g_buffers[id].tex, &g_buffers[id].fbo);
        // SurfaceFlinger keeps its own reference while the buffer is on screen.
        AHardwareBuffer_release(g_buffers[id].ahb);
        g_buffers[id] = {};
    }
}

// Clipboard pipes from the producer (CHAM_CLIPBOARD_DATA/REQUEST), for
// ClipboardShare's thread (nativeClipboardWait).
std::mutex g_clip_lock;
std::condition_variable g_clip_cond;
struct Clip {
    uint32_t type;
    bool secret;  // CHAM_CLIPBOARD_DATA's a
    int fd;
};
std::deque<Clip> g_clip;

void queue_clipboard(uint32_t type, bool secret, int fd)
{
    std::lock_guard<std::mutex> lock(g_clip_lock);
    if (g_clip.size() >= 16) {  // nobody is taking them
        close(fd);
        return;
    }
    g_clip.push_back({type, secret, fd});
    g_clip_cond.notify_one();
}

// Connections from KWin's shim, passed on by the xodos2 broker
// (nativeConnection); g_conn_event counts arrivals.
std::mutex g_conn_lock;
std::deque<int> g_conns;
int g_conn_event = -1;

void drain_conn_event()
{
    uint64_t n;
    while (read(g_conn_event, &n, sizeof n) > 0) {
    }
}

// True if a newer connection is queued. The event is drained first, so a
// later arrival still wakes the next poll.
bool connection_waiting()
{
    drain_conn_event();
    std::lock_guard<std::mutex> lock(g_conn_lock);
    return !g_conns.empty();
}

void set_mismatch(const std::string &text);

// Is the producer there? nativeStatus() asks (CHAM_PING) every couple of
// seconds while the activity is in front; these say how that stands. All in
// CLOCK_MONOTONIC ns, 0 = not set.
std::atomic<uint64_t> g_ping_sent{0};     // the last PING
std::atomic<uint64_t> g_ping_waiting{0};  // the oldest PING without a PONG yet
std::atomic<bool> g_pong_seen{false};     // this producer answers PINGs (older ones don't)
std::atomic<uint64_t> g_compositor_ms{0}; // the last PONG: how long its compositor hasn't answered it
std::atomic<uint64_t> g_lost{0};          // when the last producer's connection ended
std::atomic<uint64_t> g_status_asked{0};  // the last nativeStatus()

// Serves one producer until it leaves or a newer connection arrives.
void serve(int client, int arrivals)
{
    {
        std::lock_guard<std::mutex> lock(g_lock);
        {
            std::lock_guard<std::mutex> send_lock(g_send_lock);
            g_client = client;
            g_client_gen++;
        }
        g_displayed = -1;
        g_copy_mode = false;
        g_ping_sent = 0;
        g_ping_waiting = 0;
        g_pong_seen = false;
        g_compositor_ms = 0;
        g_lost = 0;
        send_config_locked();
    }
    LOGI("producer connected");

    bool replaced = false;
    for (;;) {
        pollfd fds[2] = {{client, POLLIN, 0}, {arrivals, POLLIN, 0}};
        if (poll(fds, 2, -1) < 0) {
            if (errno == EINTR)
                continue;
            break;
        }
        if ((fds[1].revents & POLLIN) && connection_waiting()) {
            // Newest producer wins, like a compositor restarting; tell the
            // old one so it doesn't reconnect and take the screen back.
            std::lock_guard<std::mutex> lock(g_lock);
            send_locked(CHAM_BYE, 0, CHAM_BYE_REPLACED, 0);
            replaced = true;
            break;
        }
        if (!(fds[0].revents & (POLLIN | POLLHUP | POLLERR)))
            continue;

        cham_msg msg;
        int fd = -1;
        int rc = cham_recv(client, &msg, &fd);
        if (rc <= 0) {
            if (rc < 0)
                LOGE("recv failed: %s", strerror(-rc));
            break;
        }
        switch (msg.type) {
        case CHAM_HELLO: {
            std::lock_guard<std::mutex> lock(g_lock);
            if (msg.a != CHAM_PROTO_VERSION) {
                // Built from another release: they would misread each other.
                char text[160];
                snprintf(text, sizeof text,
                         "the xodos package speaks protocol %llu, this app %d: update both to the same release",
                         (unsigned long long)msg.a, CHAM_PROTO_VERSION);
                LOGE("%s", text);
                set_mismatch(text);
                send_locked(CHAM_BYE, 0, CHAM_BYE_VERSION, CHAM_PROTO_VERSION);
                goto done;
            }
            set_mismatch("");
            g_copy_mode = (msg.b & CHAM_HELLO_COPY) != 0;
            LOGI("producer protocol v%llu%s", (unsigned long long)msg.a, g_copy_mode ? ", copy mode" : "");
            if (g_clip_offer >= 0)
                send_locked(CHAM_CLIPBOARD_OFFER, 0, (uint64_t)g_clip_offer, 0);
            break;
        }
        case CHAM_BUFFER_ADD: {
            AHardwareBuffer *ahb = nullptr;
            int err = AHardwareBuffer_recvHandleFromUnixSocket(client, &ahb);
            if (err != 0 || !ahb) {
                LOGE("buffer %u: recvHandleFromUnixSocket failed (%d)", msg.id, err);
                goto done;
            }
            add_buffer(msg.id, ahb);
            break;
        }
        case CHAM_BUFFER_REMOVE: {
            std::lock_guard<std::mutex> lock(g_lock);
            remove_buffer_locked(msg.id);
            break;
        }
        case CHAM_PRESENT:
            present(msg.id, msg.a, fd);
            fd = -1;
            break;
        case CHAM_CLIPBOARD_DATA:
        case CHAM_CLIPBOARD_REQUEST:
            if (msg.type == CHAM_CLIPBOARD_DATA) {  // the desktop copied: its text now
                std::lock_guard<std::mutex> lock(g_lock);
                g_clip_offer = -1;
            }
            if (fd >= 0)
                queue_clipboard(msg.type, msg.a != 0, fd);
            fd = -1;
            break;
        case CHAM_CURSOR: {
            std::lock_guard<std::mutex> lock(g_lock);
            // A new image not copied yet stays new (with the fence it came
            // with) when only the position changes after it.
            uint32_t id = msg.id;
            int fence = fd;
            fd = -1;
            if ((g_cursor.id & CHAM_CURSOR_NEW) && g_cursor.id != CHAM_CURSOR_HIDE && id != CHAM_CURSOR_HIDE) {
                id |= CHAM_CURSOR_NEW;
                if (fence < 0) {
                    fence = g_cursor.fence;
                    g_cursor.fence = -1;
                }
            }
            if (g_cursor.fence >= 0)
                close(g_cursor.fence);
            g_cursor = CursorState{id, CHAM_INPUT_DX(msg.a), CHAM_INPUT_DY(msg.a), msg.b, fence};
            g_cursor_dirty = true;
            break;
        }
        case CHAM_PLANE: {
            std::lock_guard<std::mutex> lock(g_lock);
            auto rect = [](uint64_t v) {
                int32_t x = (int32_t)CHAM_CURSOR_RECT_X(v), y = (int32_t)CHAM_CURSOR_RECT_Y(v);
                return ARect{x, y, x + (int32_t)CHAM_CURSOR_RECT_W(v), y + (int32_t)CHAM_CURSOR_RECT_H(v)};
            };
            g_next_plane = PlaneGeom{true, (int32_t)(msg.id & 0xffffu), (int32_t)(msg.id >> 16), rect(msg.a), rect(msg.b)};
            break;
        }
        case CHAM_SCREEN: {
            // KWin's screen went off (idle): show black, not its last frame,
            // and let the activity offer "tap to wake". Its next frame shows
            // the layer again.
            std::lock_guard<std::mutex> lock(g_lock);
            g_screen_off = msg.a != 0;
            LOGI("producer turned its screen %s", g_screen_off ? "off" : "on");
            if (g_screen_off && g_sc) {
                ASurfaceTransaction *txn = ASurfaceTransaction_create();
                ASurfaceTransaction_setVisibility(txn, g_sc, ASURFACE_TRANSACTION_VISIBILITY_HIDE);
                ASurfaceTransaction_apply(txn);
                ASurfaceTransaction_delete(txn);
            }
            break;
        }
        case CHAM_PONG:
            g_pong_seen = true;
            g_ping_waiting = 0;
            g_compositor_ms = msg.b;
            break;
        default:
            LOGE("unknown message %u", msg.type);
            break;
        }
        if (fd >= 0)
            close(fd);
    }
done:
    g_lost = (uint64_t)mono_ns();
    {
        std::lock_guard<std::mutex> lock(g_lock);
        {
            std::lock_guard<std::mutex> send_lock(g_send_lock);
            g_client = -1;  // before close(client) below: no send reaches a reused fd
            g_client_gen++;
        }
        g_displayed = -1;
        g_screen_off = false;
        for (uint32_t i = 0; i < kMaxBuffers; i++)
            remove_buffer_locked(i);
        // Don't leave the producer's last frame up (e.g. Plasma's logout
        // screen after it quit): the status line shows on black instead.
        // The next producer's first frame shows the layer again.
        g_pool_last = -1;
        if (g_cursor.fence >= 0)
            close(g_cursor.fence);
        g_cursor = CursorState{};
        g_cursor_dirty = true;  // hidden with the next producer's first frame
        g_next_plane = PlaneGeom{};
        if (g_sc) {
            ASurfaceTransaction *txn = ASurfaceTransaction_create();
            ASurfaceTransaction_setVisibility(txn, g_sc, ASURFACE_TRANSACTION_VISIBILITY_HIDE);
            ASurfaceTransaction_apply(txn);
            ASurfaceTransaction_delete(txn);
        }
    }
    close(client);
    LOGI("producer disconnected%s", replaced ? " (replaced by a new one)" : "");
}

// Human-readable state for the on-screen status line (nativeStatus()); a
// protocol mismatch stays until a matching producer connects.
std::mutex g_status_lock;
std::string g_status = "starting";
std::string g_mismatch;

void set_status(const std::string &status)
{
    std::lock_guard<std::mutex> lock(g_status_lock);
    g_status = g_mismatch.empty() ? status : g_mismatch;
}

void set_mismatch(const std::string &text)
{
    std::lock_guard<std::mutex> lock(g_status_lock);
    g_mismatch = text;
    if (!text.empty())
        g_status = text;
}

int next_connection()
{
    for (;;) {
        drain_conn_event();
        {
            std::lock_guard<std::mutex> lock(g_conn_lock);
            if (!g_conns.empty()) {
                int fd = g_conns.front();
                g_conns.pop_front();
                if (!g_conns.empty()) {
                    // A newer one is waiting: serve() replaces this one at once.
                    uint64_t one = 1;
                    write(g_conn_event, &one, sizeof one);
                }
                return fd;
            }
        }
        pollfd pfd{g_conn_event, POLLIN, 0};
        poll(&pfd, 1, -1);
    }
}

void *server_main(void *)
{
    for (;;) {
        set_status("waiting for XoDos");
        int client = next_connection();
        set_status("connected to XoDos");
        serve(client, g_conn_event);
    }
    return nullptr;
}

}  // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_app_chameleon_PresenterActivity_nativeConnection(JNIEnv *, jclass, jint fd)
{
    {
        std::lock_guard<std::mutex> lock(g_conn_lock);
        g_conns.push_back(fd);
    }
    uint64_t one = 1;
    write(g_conn_event, &one, sizeof one);
}

JNIEXPORT void JNICALL
Java_app_chameleon_PresenterActivity_nativeStart(JNIEnv *, jclass)
{
    g_conn_event = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    pthread_t thread;
    if (pthread_create(&thread, nullptr, server_main, nullptr) == 0)
        pthread_detach(thread);
}

JNIEXPORT void JNICALL
Java_app_chameleon_PresenterActivity_nativeSurfaceCreated(JNIEnv *env, jclass, jobject surface)
{
    ANativeWindow *window = ANativeWindow_fromSurface(env, surface);
    if (!window)
        return;
    ASurfaceControl *sc = ASurfaceControl_createFromWindow(window, "chameleon");
    ANativeWindow_release(window);
    ASurfaceControl *cursor = sc ? ASurfaceControl_create(sc, "chameleon-cursor") : nullptr;
    std::lock_guard<std::mutex> lock(g_lock);
    g_sc = sc;
    g_cursor_sc = cursor;
    g_cursor_dirty = true;  // its image again, with the next frame
    g_displayed = -1;
    g_vote_dirty = true;
    LOGI("surface control %s", sc ? "created" : "FAILED");
}

JNIEXPORT void JNICALL
Java_app_chameleon_PresenterActivity_nativeSurfaceChanged(JNIEnv *, jclass, jint width, jint height,
                                                                          jint window_width, jint window_height,
                                                                          jint refresh_mhz)
{
    std::lock_guard<std::mutex> lock(g_lock);
    if (width != g_width || height != g_height)
        g_cursor_dirty = true;  // placed against the surface: again with the next frame
    g_width = width;
    g_height = height;
    g_window_width = window_width;
    g_window_height = window_height;
    g_refresh_mhz = refresh_mhz;
    LOGI("surface %dx%d in a %dx%d window @ %d mHz", width, height, window_width, window_height, refresh_mhz);
    send_config_locked();
    reshow_last_locked();
}

JNIEXPORT void JNICALL
Java_app_chameleon_PresenterActivity_nativeSurfaceDestroyed(JNIEnv *, jclass)
{
    std::lock_guard<std::mutex> lock(g_lock);
    if (g_sc) {
        ASurfaceTransaction *txn = ASurfaceTransaction_create();
        ASurfaceTransaction_reparent(txn, g_sc, nullptr);
        ASurfaceTransaction_apply(txn);
        ASurfaceTransaction_delete(txn);
        ASurfaceControl_release(g_sc);
        g_sc = nullptr;
    }
    if (g_cursor_sc) {
        ASurfaceControl_release(g_cursor_sc);  // went with its parent
        g_cursor_sc = nullptr;
    }
    for (PoolBuf &p : g_cursor_pool)
        p.held = false;
    g_cursor_shown = -1;
    // Detached from the display: SurfaceFlinger drops every pool buffer.
    for (PoolBuf &p : g_pool)
        p.held = false;
    g_pool_last = g_pool_displayed;
    g_pool_last_serial = g_pool_displayed >= 0 ? g_pool[g_pool_displayed].serial : 0;
    g_pool_last_gen = g_client_gen;
    g_pool_displayed = -1;
    if (g_displayed >= 0)
        send_locked(CHAM_RELEASE, (uint32_t)g_displayed, 0, 0);
    g_displayed = -1;
    g_width = g_height = 0;
    send_config_locked();  // 0x0: producer pauses
}

JNIEXPORT jboolean JNICALL
Java_app_chameleon_PresenterActivity_nativeScreenOff(JNIEnv *, jclass)
{
    std::lock_guard<std::mutex> lock(g_lock);
    return g_client >= 0 && g_screen_off;
}

// Called twice a second while the activity is in front. Also asks the
// producer whether it is there, and says so when it or its compositor hasn't
// answered for 3 s: a frozen desktop then explains itself.
JNIEXPORT jstring JNICALL
Java_app_chameleon_PresenterActivity_nativeStatus(JNIEnv *env, jclass)
{
    std::string status;
    {
        std::lock_guard<std::mutex> lock(g_status_lock);
        status = g_status;
    }
    bool connected;
    {
        std::lock_guard<std::mutex> lock(g_lock);
        connected = g_client >= 0;
        if (connected && (g_displayed >= 0 || g_pool_displayed >= 0))
            status = "showing frames";
    }
    const uint64_t now = (uint64_t)mono_ns(), kSecond = 1000000000ull;
    if (now - g_status_asked.exchange(now) > 2 * kSecond) {
        // Back in front (nobody asked meanwhile, and the app may have been
        // frozen): what was pending says nothing about now.
        g_ping_sent = 0;
        g_ping_waiting = 0;
        g_compositor_ms = 0;
    }
    if (connected) {
        if (now - g_ping_sent >= 2 * kSecond) {
            uint64_t none = 0;
            g_ping_waiting.compare_exchange_strong(none, now);
            g_ping_sent = now;
            send_msg(CHAM_PING, 0, now, 0);
        }
        uint64_t waiting = g_ping_waiting, compositor_ms = g_compositor_ms;
        char text[128];
        if (g_pong_seen && waiting && now - waiting >= 3 * kSecond) {
            snprintf(text, sizeof text, "the desktop's service (chameleon-kernel) hasn't answered for %llu s",
                     (unsigned long long)((now - waiting) / kSecond));
            status = text;
        } else if (compositor_ms >= 3000) {
            snprintf(text, sizeof text, "the desktop hasn't responded for %llu s (its compositor is busy or stuck)",
                     (unsigned long long)(compositor_ms / 1000));
            status = text;
        }
    }
    return env->NewStringUTF(status.c_str());
}

// A producer was connected, and none has been for 3 s. If the session still
// runs (the broker says), its service is gone.
JNIEXPORT jboolean JNICALL
Java_app_chameleon_PresenterActivity_nativeLostProducer(JNIEnv *, jclass)
{
    uint64_t lost = g_lost;
    std::lock_guard<std::mutex> lock(g_lock);
    return g_client < 0 && lost && (uint64_t)mono_ns() - lost >= 3000000000ull;
}

JNIEXPORT void JNICALL
Java_app_chameleon_PresenterActivity_nativeSetFrameRateVote(JNIEnv *, jclass, jfloat hz)
{
    std::lock_guard<std::mutex> lock(g_lock);
    g_frame_rate_vote = hz;
    g_vote_dirty = true;
    LOGI("frame rate vote %.1f Hz", hz);
}

// Blocks until the producer sends a clipboard pipe: returns
// secret << 40 | CHAM_CLIPBOARD_DATA/REQUEST << 32 | fd, the fd now the
// caller's.
JNIEXPORT jlong JNICALL
Java_app_chameleon_ClipboardShare_nativeClipboardWait(JNIEnv *, jclass)
{
    std::unique_lock<std::mutex> lock(g_clip_lock);
    g_clip_cond.wait(lock, [] { return !g_clip.empty(); });
    Clip clip = g_clip.front();
    g_clip.pop_front();
    return (jlong)((uint64_t)clip.secret << 40 | (uint64_t)clip.type << 32 | (uint32_t)clip.fd);
}

// Android's clipboard has new text (CHAM_CLIPBOARD_OFFER), sensitive when
// secret; sent to the producer now, or when one connects.
JNIEXPORT void JNICALL
Java_app_chameleon_ClipboardShare_nativeClipboardOffer(JNIEnv *, jclass, jboolean secret)
{
    std::lock_guard<std::mutex> lock(g_lock);
    g_clip_offer = secret ? 1 : 0;
    send_locked(CHAM_CLIPBOARD_OFFER, 0, (uint64_t)g_clip_offer, 0);
}

// Touch, pointer and key events for the producer (CHAM_INPUT); dropped when
// no producer is connected. Not under g_lock: input never waits for a frame
// being presented.
JNIEXPORT void JNICALL
Java_app_chameleon_InputSender_nativeSendInput(JNIEnv *, jclass, jint kind, jlong a, jlong b)
{
    send_input((uint32_t)kind, (uint64_t)a, (uint64_t)b);
}

}  // extern "C"
