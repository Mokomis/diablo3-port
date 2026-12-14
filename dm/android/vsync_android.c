// [D3] Hardware VSync phase-locking on Android via AChoreographer_postFrameCallback64.
// Keeps nvnWindowAcquireTexture aligned to real display VSync edges so software pacing
// never drifts against SurfaceFlinger. Guarded by DM_VSYNC_PACE (default 1 on D3, 0 disables).
#ifdef DM_GAME_D3
#include "../host/dm.h"
#include <android/choreographer.h>
#include <android/looper.h>
#include <math.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdlib.h>
#include <time.h>

__attribute__((weak)) double mtl_display_refresh(void);

static pthread_mutex_t g_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_cv;
static AChoreographer *g_ch = NULL;
static ALooper *g_looper = NULL;
static uint64_t g_tick = 0;
static uint64_t g_last_wake_tick = 0;
static int64_t g_last_frame_ns = 0;
static uint64_t g_vsync_period_ns = 8333333ull;
static int g_posted = 0;
static _Atomic int g_inited = 0;
static _Atomic int g_ready = 0;
static _Atomic int g_paused = 0;
static _Atomic int g_enabled = -1;

static int vsync_enabled(void) {
    int e = atomic_load_explicit(&g_enabled, memory_order_relaxed);
    if (e < 0) {
        const char *env = getenv("DM_VSYNC_PACE");
        e = (env && atoi(env) == 0) ? 0 : 1;
        atomic_store_explicit(&g_enabled, e, memory_order_relaxed);
    }
    return e;
}

static void vsync_cb(int64_t frame_time_ns, void *data) {
    (void)data;
    pthread_mutex_lock(&g_mu);
    g_posted = 0;
    if (g_last_frame_ns > 0) {
        int64_t d = frame_time_ns - g_last_frame_ns;
        if (d > 2000000 && d < 50000000) g_vsync_period_ns = (uint64_t)d;
    }
    g_last_frame_ns = frame_time_ns;
    g_tick++;
    pthread_cond_broadcast(&g_cv);
    int want = !atomic_load_explicit(&g_paused, memory_order_relaxed);
    if (want) g_posted = 1;
    pthread_mutex_unlock(&g_mu);
    if (want && g_ch) AChoreographer_postFrameCallback64(g_ch, vsync_cb, NULL);
}

static void *vsync_thread(void *arg) {
    (void)arg;
    pthread_setname_np(pthread_self(), "dm-vsync");
    ALooper *looper = ALooper_prepare(ALOOPER_PREPARE_ALLOW_NON_CALLBACKS);
    AChoreographer *ch = AChoreographer_getInstance();
    if (!looper || !ch) {
        LOG("【红】[vsync] AChoreographer_getInstance failed: hardware VSync pacer off");
        return NULL;
    }
    pthread_mutex_lock(&g_mu);
    g_looper = looper;
    g_ch = ch;
    pthread_mutex_unlock(&g_mu);
    atomic_store_explicit(&g_ready, 1, memory_order_release);
    LOG("[vsync] AChoreographer hardware VSync pacer ready (DM_VSYNC_PACE=0 disables)");
    for (;;) {
        pthread_mutex_lock(&g_mu);
        int need = !g_posted && !atomic_load_explicit(&g_paused, memory_order_relaxed);
        if (need) g_posted = 1;
        pthread_mutex_unlock(&g_mu);
        if (need) AChoreographer_postFrameCallback64(ch, vsync_cb, NULL);
        ALooper_pollOnce(-1, NULL, NULL, NULL);
    }
    return NULL;
}

static void ensure_started(void) {
    if (!vsync_enabled()) return;
    int expected = 0;
    if (!atomic_compare_exchange_strong(&g_inited, &expected, 1)) return;
    pthread_condattr_t attr;
    pthread_condattr_init(&attr);
    pthread_condattr_setclock(&attr, CLOCK_MONOTONIC);
    pthread_cond_init(&g_cv, &attr);
    pthread_condattr_destroy(&attr);
    pthread_t th;
    if (pthread_create(&th, NULL, vsync_thread, NULL) == 0) {
        pthread_detach(th);
    } else {
        LOG("【红】[vsync] pthread_create failed: hardware VSync pacer off");
    }
}

void dm_android_vsync_pause(int paused);
void dm_android_vsync_pause(int paused) {
    int was = atomic_exchange_explicit(&g_paused, paused ? 1 : 0, memory_order_relaxed);
    if (paused != was) {
        pthread_mutex_lock(&g_mu);
        g_last_wake_tick = 0;
        ALooper *looper = g_looper;
        if (paused) pthread_cond_broadcast(&g_cv);
        pthread_mutex_unlock(&g_mu);
        if (!paused && looper) ALooper_wake(looper);
    }
}

int dm_android_vsync_active(void);
int dm_android_vsync_active(void) {
    ensure_started();
    if (!vsync_enabled() || !atomic_load_explicit(&g_ready, memory_order_acquire)) return 0;
    if (atomic_load_explicit(&g_paused, memory_order_relaxed)) return 0;
    pthread_mutex_lock(&g_mu);
    uint64_t t = g_tick;
    pthread_mutex_unlock(&g_mu);
    return t > 0 ? 1 : 0;
}

int dm_android_vsync_wait(uint64_t timeout_ns, uint64_t period_ns);
int dm_android_vsync_wait(uint64_t timeout_ns, uint64_t period_ns) {
    if (!dm_android_vsync_active() || !period_ns) return 0;
    double hz = mtl_display_refresh ? mtl_display_refresh() : 0.0;
    pthread_mutex_lock(&g_mu);
    uint64_t vsync_ns = hz > 10.0 ? (uint64_t)(1e9 / hz + 0.5) : g_vsync_period_ns;
    if (!vsync_ns) vsync_ns = 8333333ull;
    uint64_t div = (uint64_t)llround((double)period_ns / (double)vsync_ns);
    if (div < 1) div = 1;
    uint64_t next_tick = g_last_wake_tick ? (g_last_wake_tick + div) : (g_tick + 1);
    if (g_tick >= next_tick) {
        g_last_wake_tick = g_tick;
        pthread_mutex_unlock(&g_mu);
        return 1;
    }
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    uint64_t ns = (uint64_t)ts.tv_nsec + timeout_ns;
    ts.tv_sec += (time_t)(ns / 1000000000ull);
    ts.tv_nsec = (long)(ns % 1000000000ull);
    while (g_tick < next_tick && !atomic_load_explicit(&g_paused, memory_order_relaxed)) {
        if (pthread_cond_timedwait(&g_cv, &g_mu, &ts) != 0) break;
    }
    int ok = g_tick >= next_tick;
    g_last_wake_tick = ok ? g_tick : 0;
    pthread_mutex_unlock(&g_mu);
    return ok;
}
#else
#include <stdint.h>
void dm_android_vsync_pause(int paused) { (void)paused; }
int dm_android_vsync_active(void) { return 0; }
int dm_android_vsync_wait(uint64_t timeout_ns, uint64_t period_ns) { (void)timeout_ns; (void)period_ns; return 0; }
#endif
