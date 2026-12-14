// [D3] 120 FPS frame clock + CActorMovement::Interpolate fix (ported from Diablo3Recomp hle/d3_clock.c & NSD3Recomp),
// plus optional 2048x2048 shadow map (+ 500 MB graphics heap) and full effects in co-op.
// Verified against Diablo III Eternal Collection update 2.7.7 (main build-id 2607a74f).
#ifdef DM_GAME_D3
#include "hle.h"
#include "dm.h"
#include "../gfx/nvn/nvn_pace.h"
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>

__attribute__((weak)) double dm_pace_cap_hz(void);
__attribute__((weak)) double mtl_display_refresh(void);
extern void d3_actor_time_tramp(void) __attribute__((weak));
extern unsigned dm_d3_gfx_extra_mb;

uint8_t *g_d3_clock_base = NULL;

enum {
    CLK_GOT_GAME     = 0x114a840,
    CLK_GAME         = 0x1905610,
    CLK_FRAME_FN     = 0x40810,
    CLK_CLOCK_NOW    = 0xa49c30,
    CLK_ACTOR_SITE   = 0x2b6f40,
    CLK_SHADOW_SIZE  = 0x158488,
    CLK_GFX_HEAP     = 0xa36c34,
    CLK_COOP_LOWFX   = 0x27be30,
    CLK_IDPROGRESS   = 0x206340,
    CLK_ID_CRAFT_CHK = 0x20636c,
};

static const uint32_t k_frame[4] = {0xd105c3ffu, 0x6d0d3befu, 0x6d0e33edu, 0x6d0f2bebu};
static const uint32_t k_clock_now[2] = {0xa9bf7bfdu, 0x910003fdu};
static const uint32_t k_actor_site[5] = {0x900074a8u, 0xf9442108u, 0xf9400908u, 0xbd423800u, 0xbd406102u};
static const uint32_t k_shadow_orig   = 0x321603f4u;   // mov w20, #0x400
static const uint32_t k_coop_orig     = 0xb9406000u;   // ldr w0, [x0, #0x60]
static const uint32_t k_id_craft_orig = 0x1e213800u;   // fmov s0, #1.0 (before Instant Crafting patch)

typedef uint32_t (*frame_fn_t)(uint32_t game_t);
typedef uint32_t (*clock_now_fn_t)(void);

static frame_fn_t g_orig_frame_fn = NULL;
static clock_now_fn_t g_clock_now_fn = NULL;
static _Atomic int g_clock120_on = 1;

static int is_120hz_mode(void) {
    double scr = mtl_display_refresh ? mtl_display_refresh() : 0.0;
    double cap = dm_pace_cap_hz ? dm_pace_cap_hz() : 0.0;
    if (cap <= 0.0) return 0;
    double eff = nvn_pace_cap_hz(scr, cap);
    return eff >= 115.0 && eff <= 125.0;
}

static int patch_words(uint8_t *base, uint32_t off, const uint32_t *words, int n) {
    uint32_t *at = (uint32_t *)(base + off);
    uint8_t *pg = (uint8_t *)((uintptr_t)at & ~(uintptr_t)0x3FFFull);
    uint8_t *end = (uint8_t *)(at + n);
    size_t len = (size_t)(((uintptr_t)end - (uintptr_t)pg + 0x3FFFull) & ~(uintptr_t)0x3FFFull);
    if (mprotect(pg, len, PROT_READ | PROT_WRITE)) return -1;
    for (int i = 0; i < n; i++) at[i] = words[i];
    if (mprotect(pg, len, PROT_READ | PROT_EXEC)) die("[d3clock] mprotect RX");
    __builtin___clear_cache((char *)at, (char *)end);
    return 0;
}

static uint32_t d3_frame_time(uint32_t game_t, uint32_t now, uint64_t game) {
    static bool have = false;
    static uint32_t t = 0;
    static int logged = 0;

    if (!atomic_load_explicit(&g_clock120_on, memory_order_relaxed) || !game || !is_120hz_mode()) {
        have = false;
        return game_t;
    }
    int32_t behind = have ? (int32_t)(now - t) : 0;
    if (!have || behind > 150 || behind < -150) {
        if (!logged++) {
            LOG("[d3clock] 120 fps: fixed half-step frame clock active (25 units/frame, 1/3000 s)");
        }
        have = true;
        t = now;
    } else {
        int k = (behind + 13) / 25;
        if (k < 1) k = 1;
        t += 25u * (uint32_t)k;
    }
    *(uint64_t *)(uintptr_t)(game + 0x2398) = (uint64_t)t;
    *(uint64_t *)(uintptr_t)(game + 0x23a0) = 25;
    return t;
}

__attribute__((noinline)) static uint32_t d3_frame_hook(uint32_t game_t) {
    uint32_t now = g_clock_now_fn();
    uint32_t t = d3_frame_time(game_t, now, (uint64_t)(uintptr_t)(g_d3_clock_base + CLK_GAME));
    return g_orig_frame_fn(t);
}

uint32_t d3_actor_time(uint64_t cg, uint64_t mv, uint32_t orig) {
    (void)mv;
    if (!cg || !atomic_load_explicit(&g_clock120_on, memory_order_relaxed) || !is_120hz_mode()) return orig;
    uint64_t pf = *(const uint64_t *)(uintptr_t)(cg + 0x800);
    if (pf && (*(const uint32_t *)(uintptr_t)pf & (3u << 9))) return orig;   // paused
    const uint32_t *clk = (const uint32_t *)(uintptr_t)(cg + 0x34);          // tClientClock
    if (clk[4] != 60) return orig;
    if (!*(const uint32_t *)(uintptr_t)(cg + 0x7ec)) return orig;             // not the frame's last clock step
    int32_t rem = (int32_t)(clk[2] - clk[3]);                               // usedClock - usedGame
    if (rem < 0 || rem > 49) return orig;
    uint32_t ticks = *(const uint32_t *)(uintptr_t)(cg + 0x54);
    float t = (float)ticks * (1.0f / 60.0f) - (float)(50 - rem) / 3000.0f;
    static int said = 0;
    if (!said++) LOG("[d3clock] 120 fps: CActorMovement::Interpolate using sub-tick frame time");
    uint32_t u;
    memcpy(&u, &t, 4);
    return u;
}

static uint64_t clk_now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ull + (uint64_t)ts.tv_nsec;
}

static float d3_idprogress_hook(uint32_t end, uint32_t dur) {
    if (!dur || !g_d3_clock_base) return 1.0f;
    uint32_t cur = *(const volatile uint32_t *)(g_d3_clock_base + CLK_GAME + 0x94);
    int32_t left = (int32_t)(end - cur);
    uint32_t gone = dur - (uint32_t)(left < 0 ? 0 : left > (int32_t)dur ? (int32_t)dur : left);
    static struct { uint32_t end, dur; uint64_t t0; } seen[4];
    static unsigned next;
    uint64_t now = clk_now_ns();
    uint64_t span = (uint64_t)dur * 1000000000ull / 60ull;
    int i = 0;
    while (i < 4 && !(seen[i].t0 && seen[i].end == end && seen[i].dur == dur)) i++;
    if (i == 4) {
        i = (int)(next++ & 3u);
        seen[i].end = end;
        seen[i].dur = dur;
        uint64_t el = (uint64_t)gone * 1000000000ull / 60ull;
        seen[i].t0 = now > el ? now - el : 1ull;
    }
    uint64_t t = now > seen[i].t0 ? now - seen[i].t0 : 0;
    return t >= span ? 1.0f : (float)((double)t / (double)span);
}

void dm_d3_clock_install(void);
void dm_d3_clock_install(void) {
    module_t *m = NULL;
    for (int i = 0; i < g_nmod; i++) if (!strcmp(g_mod[i].name, "main")) m = &g_mod[i];
    if (!m) return;

    const char *sh_env = getenv("DM_D3_SHADOWS");
    if (sh_env && atoi(sh_env) != 0) {
        const uint32_t cur_hp = m->text_end >= CLK_GFX_HEAP + 4 ? *(const uint32_t *)(m->base + CLK_GFX_HEAP) : 0;
        if (m->text_end >= CLK_GFX_HEAP + 4 &&
            *(const uint32_t *)(m->base + CLK_SHADOW_SIZE) == k_shadow_orig &&
            (cur_hp & 0xffe0001fu) == 0x52a00013u) {
            unsigned cur_mb = ((cur_hp >> 5) & 0xffffu) >> 4;
            unsigned want_mb = cur_mb < 500u ? 500u : (cur_mb + 64u);
            if (want_mb > 800u) want_mb = 800u;
            want_mb = (want_mb + 15u) & ~15u;
            const uint32_t sh_w = 0x52810014u;   // mov w20, #0x800 (2048)
            const uint32_t hp_w = 0x52a00013u | (((want_mb << 4) & 0xffffu) << 5);
            if (!patch_words(m->base, CLK_SHADOW_SIZE, &sh_w, 1) &&
                !patch_words(m->base, CLK_GFX_HEAP, &hp_w, 1)) {
                dm_d3_gfx_extra_mb = want_mb > 372u ? want_mb - 372u : 0u;
                LOG("[d3clock] sharper shadows: 2048 shadow map + %u MB graphics heap (was %u MB)", want_mb, cur_mb);
            } else {
                LOG("【红】[d3clock] sharper shadows: mprotect RW failed");
            }
        } else {
            LOG("【红】[d3clock] sharper shadows: site mismatch (left at 1024)");
        }
    }

    const char *fx_env = getenv("DM_D3_COOPFX");
    if (!fx_env || atoi(fx_env) != 0) {
        if (m->text_end >= CLK_COOP_LOWFX + 4 &&
            *(const uint32_t *)(m->base + CLK_COOP_LOWFX) == k_coop_orig) {
            const uint32_t fx_w = 0x52800000u;   // mov w0, #0
            if (!patch_words(m->base, CLK_COOP_LOWFX, &fx_w, 1)) {
                LOG("[d3clock] full effects in co-op enabled (DM_D3_COOPFX=1)");
            }
        } else {
            LOG("【红】[d3clock] full effects in co-op: site mismatch");
        }
    }

    const char *clk_env = getenv("DM_D3_CLOCK120");
    if (clk_env && atoi(clk_env) == 0) {
        atomic_store(&g_clock120_on, 0);
        LOG("[d3clock] DM_D3_CLOCK120=0: 120 fps clock & actor interpolation disabled");
        return;
    }

    if (m->text_end < CLK_CLOCK_NOW + sizeof k_clock_now ||
        m->size < CLK_GAME + 0x23a8 ||
        memcmp(m->base + CLK_FRAME_FN, k_frame, sizeof k_frame) ||
        memcmp(m->base + CLK_CLOCK_NOW, k_clock_now, sizeof k_clock_now) ||
        memcmp(m->base + CLK_ACTOR_SITE, k_actor_site, sizeof k_actor_site) ||
        *(const uint64_t *)(m->base + CLK_GOT_GAME) != (uint64_t)(uintptr_t)(m->base + CLK_GAME)) {
        LOG("【红】[d3clock] main is not D3 update 2.7.7 (build 2607a74f): 120 fps clock/actor hooks skipped");
        return;
    }

    if (!d3_actor_time_tramp) {
        LOG("【红】[d3clock] d3_actor_time_tramp missing: 120 fps hooks skipped");
        return;
    }

    long pg_raw = sysconf(_SC_PAGESIZE);
    size_t pg_sz = pg_raw > 0 ? (size_t)pg_raw : 0x4000u;
    if (pg_sz < 0x4000u) pg_sz = 0x4000u;
    uint32_t *tramp = (uint32_t *)mmap(NULL, pg_sz, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (tramp == MAP_FAILED) {
        LOG("【红】[d3clock] mmap trampoline failed: 120 fps hooks skipped");
        return;
    }
    for (int i = 0; i < 4; i++) tramp[i] = k_frame[i];
    uint64_t resume = (uint64_t)(uintptr_t)(m->base + CLK_FRAME_FN + 16);
    tramp[4] = 0x58000050u;   // ldr x16, #8
    tramp[5] = 0xd61f0200u;   // br x16
    tramp[6] = (uint32_t)resume;
    tramp[7] = (uint32_t)(resume >> 32);
    if (mprotect(tramp, pg_sz, PROT_READ | PROT_EXEC)) die("[d3clock] trampoline mprotect RX");
    __builtin___clear_cache((char *)tramp, (char *)(tramp + 8));

    g_d3_clock_base = m->base;
    g_orig_frame_fn = (frame_fn_t)(void *)tramp;
    g_clock_now_fn = (clock_now_fn_t)(void *)(m->base + CLK_CLOCK_NOW);

    uint64_t fn_to = (uint64_t)(uintptr_t)d3_frame_hook;
    uint32_t fn_jmp[4] = {0x58000050u, 0xd61f0200u, (uint32_t)fn_to, (uint32_t)(fn_to >> 32)};
    if (patch_words(m->base, CLK_FRAME_FN, fn_jmp, 4)) {
        LOG("【红】[d3clock] mprotect RW failed at frame clock site");
        return;
    }

    uint64_t ac_to = (uint64_t)(uintptr_t)d3_actor_time_tramp;
    uint32_t ac_jmp[4] = {0x58000050u, 0xd61f0200u, (uint32_t)ac_to, (uint32_t)(ac_to >> 32)};
    if (patch_words(m->base, CLK_ACTOR_SITE, ac_jmp, 4)) {
        LOG("【红】[d3clock] mprotect RW failed at actor interpolation site");
        return;
    }

    LOG("[d3clock] installed: frame clock main+%#x + actor interpolation main+%#x (active at 120 Hz; DM_D3_CLOCK120=0 disables)",
        CLK_FRAME_FN, CLK_ACTOR_SITE);

    const char *id_env = getenv("DM_D3_IDENTIFY_FRAMES");
    if (!id_env || atoi(id_env) == 0) {
        if (m->text_end >= CLK_ID_CRAFT_CHK + 4) {
            uint32_t wchk = *(const uint32_t *)(m->base + CLK_ID_CRAFT_CHK);
            if (wchk == k_id_craft_orig) {
                uint64_t id_to = (uint64_t)(uintptr_t)d3_idprogress_hook;
                uint32_t id_jmp[4] = {0x58000050u, 0xd61f0200u, (uint32_t)id_to, (uint32_t)(id_to >> 32)};
                if (!patch_words(m->base, CLK_IDPROGRESS, id_jmp, 4)) {
                    LOG("[d3clock] 120 fps: real-time identify & gem upgrade bar timing installed (main+%#x)", CLK_IDPROGRESS);
                } else {
                    LOG("【红】[d3clock] mprotect RW failed at identify progress site");
                }
            } else if (wchk == 0xd503201fu) {
                LOG("[d3clock] real-time identify bar skipped (Instant Crafting active)");
            }
        }
    }
}
#endif
