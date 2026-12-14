// On-device 2x AI HD texture pack builder for Diablo III Switch archives.
// Reads base + Update CPK v7 archives (reusing the exact CPK v7 / DFvN / Tegra block-linear
// layout from Diablo3Recomp d3_ps4tex.c), upscales eligible diffuse BC1/BC2/BC3 textures 2x
// on Vulkan compute via d3_hdtex_vk, and streams hotfix archives into <romfs>/Update2/CPKs.
#ifdef DM_GAME_D3
#include "d3_hdtex.h"
#include "../android/d3_hdtex_vk.h"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>
#include <zlib.h>

#define TEX_DEF 0x10
#define ARCHIVE_BYTES (1ull << 30)
#define CPK_MAGIC 0xA1B2C3D4u
#define CPK_CS 16384u
#define CPK_PER (CPK_CS - 17u)
#define SECTOR_CACHE 4

static pthread_mutex_t g_mu = PTHREAD_MUTEX_INITIALIZER;
static int g_thread_live = 0;
static _Atomic int g_state = 0;       // 0 idle, 1 running, 2 done, 3 cancelled, -1 error
static _Atomic int g_cancel = 0;
static _Atomic int g_preset = 0;      // 0 Max Quality, 1 Balanced, 2 Fast Full
static _Atomic int g_done = 0;
static _Atomic int g_total = 0;
static _Atomic int g_tps_x10 = 0;
static _Atomic int g_eta_sec = 0;
static char g_msg[256] = "Idle";
static char g_req_romfs[1024];
static char g_req_weights[1024];

static void set_msg(const char *fmt, ...) {
    char buf[256];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof buf, fmt, ap);
    va_end(ap);
    pthread_mutex_lock(&g_mu);
    snprintf(g_msg, sizeof g_msg, "%s", buf);
    pthread_mutex_unlock(&g_mu);
}

static uint64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000ull + (uint64_t)(ts.tv_nsec / 1000000ull);
}

// ---- byte / buffer primitives

static uint16_t rd16(const uint8_t *p) { return (uint16_t)(p[0] | p[1] << 8); }
static uint32_t rd32(const uint8_t *p) { return (uint32_t)p[0] | (uint32_t)p[1] << 8 | (uint32_t)p[2] << 16 | (uint32_t)p[3] << 24; }
static uint64_t rd64(const uint8_t *p) { return rd32(p) | (uint64_t)rd32(p + 4) << 32; }
static void wr16(uint8_t *p, uint32_t v) { p[0] = (uint8_t)v; p[1] = (uint8_t)(v >> 8); }
static void wr32(uint8_t *p, uint32_t v) { wr16(p, v); wr16(p + 2, v >> 16); }
static void wr64(uint8_t *p, uint64_t v) { wr32(p, (uint32_t)v); wr32(p + 4, (uint32_t)(v >> 32)); }
static uint64_t min64(uint64_t a, uint64_t b) { return a < b ? a : b; }
static uint64_t max64(uint64_t a, uint64_t b) { return a > b ? a : b; }
static int bit_length(uint64_t v) { int n = 0; while (v) { n++; v >>= 1; } return n; }
static int bits_for(uint64_t v) { int n = bit_length(v); return n ? n : 1; }

typedef struct { uint8_t *p; size_t n, cap; int oom; } Buf;
static int buf_reserve(Buf *b, size_t need) {
    if (need <= b->cap) return 0;
    size_t cap = b->cap ? b->cap : 4096;
    while (cap < need) cap *= 2;
    uint8_t *p = realloc(b->p, cap);
    if (!p) { b->oom = 1; return -1; }
    b->p = p; b->cap = cap;
    return 0;
}
static int buf_put(Buf *b, const void *d, size_t n) {
    if (buf_reserve(b, b->n + n)) return -1;
    memcpy(b->p + b->n, d, n);
    b->n += n;
    return 0;
}
static int buf_zeros(Buf *b, size_t n) {
    if (buf_reserve(b, b->n + n)) return -1;
    memset(b->p + b->n, 0, n);
    b->n += n;
    return 0;
}
static void buf_free(Buf *b) { free(b->p); memset(b, 0, sizeof *b); }

static uint8_t lower1(uint8_t c) { return (c >= 'A' && c <= 'Z') ? (uint8_t)(c + 32) : c; }
static uint64_t name_hash(const char *s) {
    uint64_t h = 0xCBF29CE484222325ull;
    for (const unsigned char *p = (const unsigned char *)s; *p; p++) {
        uint8_t b = *p < 128 ? lower1(*p) : '?';
        h = 0x100000001B3ull * (h ^ b);
    }
    return h;
}

typedef struct { char *buf; size_t at, cap; } Chunk;
typedef struct { Chunk *c; int n, cap; } Pool;
static const char *pool_str(Pool *p, const char *s, size_t n) {
    size_t need = n + 1;
    if (!p->n || p->c[p->n - 1].at + need > p->c[p->n - 1].cap) {
        if (p->n == p->cap) {
            int cap = p->cap ? p->cap * 2 : 16;
            Chunk *v = realloc(p->c, cap * sizeof *v);
            if (!v) return NULL;
            p->c = v; p->cap = cap;
        }
        size_t sz = need > (1u << 20) ? need : (1u << 20);
        char *buf = malloc(sz);
        if (!buf) return NULL;
        p->c[p->n++] = (Chunk){ buf, 0, sz };
    }
    Chunk *c = &p->c[p->n - 1];
    char *r = c->buf + c->at;
    memcpy(r, s, n); r[n] = 0;
    c->at += need;
    return r;
}
static void pool_free(Pool *p) {
    for (int i = 0; i < p->n; i++) free(p->c[i].buf);
    free(p->c); memset(p, 0, sizeof *p);
}

typedef struct { uint64_t *h; const char **k; int *v; int n, cap; } Table;
static int table_slot(const Table *t, uint64_t h, const char *k) {
    uint32_t i = (uint32_t)(h & (uint64_t)(t->cap - 1));
    while (t->v[i] >= 0 && (t->h[i] != h || (k && strcmp(t->k[i], k))))
        i = (i + 1) & (uint32_t)(t->cap - 1);
    return (int)i;
}
static int table_put(Table *t, uint64_t h, const char *k, int v) {
    if ((t->n + 1) * 10 >= t->cap * 7) {
        int cap = t->cap ? t->cap * 2 : 2048;
        Table n = { malloc((size_t)cap * sizeof *n.h), k ? malloc((size_t)cap * sizeof *n.k) : NULL,
                    malloc((size_t)cap * sizeof *n.v), t->n, cap };
        if (!n.h || (k && !n.k) || !n.v) { free(n.h); free(n.k); free(n.v); return -2; }
        for (int i = 0; i < cap; i++) n.v[i] = -1;
        for (int i = 0; i < t->cap; i++) if (t->v[i] >= 0) {
            int j = table_slot(&n, t->h[i], k ? t->k[i] : NULL);
            n.h[j] = t->h[i]; n.v[j] = t->v[i];
            if (k) n.k[j] = t->k[i];
        }
        free(t->h); free(t->k); free(t->v);
        *t = n;
    }
    int j = table_slot(t, h, k), old = t->v[j];
    t->h[j] = h; t->v[j] = v;
    if (k) t->k[j] = k;
    if (old < 0) t->n++;
    return old;
}
static int table_get(const Table *t, uint64_t h, const char *k) {
    return t->cap ? t->v[table_slot(t, h, k)] : -1;
}
static void table_free(Table *t) { free(t->h); free(t->k); free(t->v); memset(t, 0, sizeof *t); }

typedef struct { char **v; int n, cap; } StrList;
static int list_push(StrList *l, const char *s) {
    if (l->n == l->cap) {
        int cap = l->cap ? l->cap * 2 : 32;
        char **v = realloc(l->v, (size_t)cap * sizeof *v);
        if (!v) return -1;
        l->v = v; l->cap = cap;
    }
    char *copy = strdup(s);
    if (!copy) return -1;
    l->v[l->n++] = copy;
    return 0;
}
static void list_free(StrList *l) {
    for (int i = 0; i < l->n; i++) free(l->v[i]);
    free(l->v); memset(l, 0, sizeof *l);
}

static char *path_join(const char *a, const char *b) {
    size_t na = strlen(a), nb = strlen(b);
    char *p = malloc(na + nb + 2);
    if (!p) return NULL;
    memcpy(p, a, na);
    if (na && a[na - 1] != '/') p[na++] = '/';
    memcpy(p + na, b, nb + 1);
    return p;
}
static const char *base_name(const char *p) {
    const char *s = strrchr(p, '/');
    return s ? s + 1 : p;
}
static int is_dir(const char *path) {
    struct stat st;
    return stat(path, &st) == 0 && S_ISDIR(st.st_mode);
}
static int make_dirs(const char *path) {
    if (is_dir(path)) return 0;
    char *p = strdup(path);
    if (!p) return -1;
    for (char *s = p + 1; *s; s++) {
        if (*s != '/') continue;
        *s = 0;
        if (!is_dir(p)) mkdir(p, 0777);
        *s = '/';
    }
    mkdir(p, 0777);
    free(p);
    return is_dir(path) ? 0 : -1;
}
static int list_dir(const char *dir, StrList *out) {
    DIR *d = opendir(dir);
    if (!d) return 0;
    struct dirent *e;
    int r = 0;
    while (r == 0 && (e = readdir(d))) {
        if (strcmp(e->d_name, ".") && strcmp(e->d_name, "..")) r = list_push(out, e->d_name);
    }
    closedir(d);
    return r;
}

typedef struct { const uint8_t *p; uint64_t n; } Mapped;
static int map_file(Mapped *m, const char *path) {
    memset(m, 0, sizeof *m);
    int fd = open(path, O_RDONLY);
    if (fd < 0) return -1;
    struct stat st;
    if (fstat(fd, &st) || st.st_size <= 0) { close(fd); return -1; }
    void *p = mmap(NULL, (size_t)st.st_size, PROT_READ, MAP_PRIVATE, fd, 0);
    close(fd);
    if (p == MAP_FAILED) return -1;
    m->p = p; m->n = (uint64_t)st.st_size;
    return 0;
}
static void unmap_file(Mapped *m) {
    if (m->p) munmap((void *)m->p, (size_t)m->n);
    memset(m, 0, sizeof *m);
}

// ---- CPK v7 reader

typedef struct { const char *name; uint64_t size, off; } Entry;
typedef struct { int64_t idx; Buf data; } Sector;
typedef struct {
    char *path;
    const char *base;
    int is_patch;
    Mapped f;
    int compressed;
    uint64_t first, cs, csc;
    uint64_t *cs2do;
    Entry *e;
    int ne;
    Sector cache[SECTOR_CACHE];
    int cache_next;
} Archive;

static uint64_t bits_at(const uint8_t *p, uint64_t bit, int width) {
    uint64_t v = 0;
    const uint8_t *b = p + (bit >> 3);
    int off = (int)(bit & 7);
    while (width > 0) {
        int avail = 8 - off, take = width < avail ? width : avail;
        v = v << take | (uint64_t)((*b >> (avail - take)) & ((1u << take) - 1));
        width -= take; off = 0; b++;
    }
    return v;
}

typedef struct { uint64_t size, lcount, lindex; } Row;
typedef struct {
    z_stream z;
    int z_ready;
    uint8_t *xor_buf;
} ZCtx;

static int archive_index(Archive *a, Pool *pool) {
    const uint8_t *m = a->f.p;
    uint64_t len = a->f.n;
    if (len < 0x48 || rd32(m) != CPK_MAGIC || rd32(m + 4) != 7) return -1;
    int64_t dsize = (int64_t)rd64(m + 8);
    uint32_t flags = rd32(m + 16);
    int32_t fc = (int32_t)rd32(m + 20), lc = (int32_t)rd32(m + 24), hs = (int32_t)rd32(m + 28);
    int fsb = (int32_t)rd32(m + 32), lcb = (int32_t)rd32(m + 36), lib = (int32_t)rd32(m + 40);
    int locb = (int32_t)rd32(m + 44), csb = (int32_t)rd32(m + 48), dsb = (int32_t)rd32(m + 52);
    uint32_t rs = rd32(m + 60), cs = rd32(m + 64);
    a->compressed = (flags & 2) != 0;
    if (fc == 0) { a->csc = 0; return 0; }
    if (fc < 0 || lc < 0 || hs < 0 || dsize < 0 || fsb < 0 || fsb > 64 || lcb < 0 || lcb > 64 || lib < 0 || lib > 64 ||
        locb < 0 || locb > 64 || csb < 0 || csb > 64 || dsb < 0 || dsb > 64 || !rs || !cs) return -1;

    uint64_t pos = 0x48, rec = 64 + (uint64_t)fsb + lcb + lib, nb = ((uint64_t)fc * rec + 7) / 8;
    if (pos + nb > len) return -1;
    Row *rows = malloc((size_t)fc * sizeof *rows);
    Table byhash = { 0 }, byname = { 0 };
    int r = -1;
    if (!rows) goto out;
    for (int32_t i = 0; i < fc; i++) {
        uint64_t b = (uint64_t)i * rec;
        uint64_t h = bits_at(m + pos, b, 64);
        rows[i].size = bits_at(m + pos, b + 64, fsb);
        rows[i].lcount = bits_at(m + pos, b + 64 + fsb, lcb);
        rows[i].lindex = bits_at(m + pos, b + 64 + fsb + lcb, lib);
        if (table_put(&byhash, h, NULL, i) == -2) goto out;
    }
    pos += nb;
    uint64_t locs_at = pos, lb = ((uint64_t)lc * locb + 7) / 8;
    if (pos + lb > len) goto out;
    pos += lb;
    if (flags & 8) a->first = (uint64_t)hs;
    else {
        a->first = ((uint64_t)rs * (uint64_t)hs) & 0xFFFF0000u;
        if (a->first % rs) a->first += rs;
    }
    a->cs = cs;
    if (a->compressed) {
        int64_t t = (int64_t)cs + (int64_t)len - 1 - (int64_t)a->first;
        a->csc = t > 0 ? (uint64_t)t / cs : 0;
        uint64_t cb = (a->csc * csb + 7) / 8;
        if (pos + cb > len || !(a->cs2do = malloc((a->csc + 1) * sizeof *a->cs2do))) goto out;
        for (uint64_t i = 0; i < a->csc; i++) a->cs2do[i] = bits_at(m + pos, i * csb, csb);
        pos += cb;
        uint64_t d = dsb ? (uint64_t)dsb : (uint64_t)bit_length(a->csc);
        pos += (d * (((uint64_t)dsize + cs - 1) / cs) + 7) / 8;
    }
    if (pos + 4ull * (uint64_t)fc > len) goto out;
    if (!(a->e = malloc((size_t)fc * sizeof *a->e))) goto out;
    uint64_t names = pos + 4ull * (uint64_t)fc;
    for (int32_t i = 0; i < fc; i++) {
        uint64_t p = names + rd32(m + pos + 4ull * (uint64_t)i);
        const uint8_t *z = p < len ? memchr(m + p, 0, len - p) : NULL;
        uint64_t e = z ? (uint64_t)(z - m) : len - 1;
        const char *name = pool_str(pool, (const char *)m + min64(p, len), e > p ? e - p : 0);
        if (!name) goto out;
        int ri = table_get(&byhash, name_hash(name), NULL);
        if (ri < 0) continue;
        Entry en = { name, rows[ri].size,
                     rows[ri].lcount > 0 && rows[ri].lindex < (uint64_t)lc ? bits_at(m + locs_at, rows[ri].lindex * locb, locb) : 0 };
        int old = table_put(&byname, name_hash(name), name, a->ne);
        if (old == -2) goto out;
        if (old >= 0) {
            a->e[old] = en;
            table_put(&byname, name_hash(name), name, old);
        } else a->e[a->ne++] = en;
    }
    r = 0;
out:
    free(rows);
    table_free(&byhash); table_free(&byname);
    return r;
}

static int inflate_packet(ZCtx *zc, const uint8_t *z, uint64_t zn, uint8_t *out, uint64_t n) {
    if (!zc->z_ready) {
        memset(&zc->z, 0, sizeof zc->z);
        if (inflateInit(&zc->z) != Z_OK) return -1;
        zc->z_ready = 1;
    } else if (inflateReset(&zc->z) != Z_OK) return -1;
    uint8_t spill[4096];
    int over = n == 0;
    uint64_t got = 0;
    zc->z.next_in = (Bytef *)z; zc->z.avail_in = (uInt)zn;
    zc->z.next_out = over ? spill : out; zc->z.avail_out = over ? sizeof spill : (uInt)n;
    for (;;) {
        int r = inflate(&zc->z, Z_NO_FLUSH);
        if (!over) got = n - zc->z.avail_out;
        if (r == Z_STREAM_END || r == Z_BUF_ERROR) break;
        if (r != Z_OK) return -1;
        if (zc->z.avail_out == 0) { over = 1; zc->z.next_out = spill; zc->z.avail_out = sizeof spill; }
    }
    if (got < n) memset(out + got, 0, n - got);
    return 0;
}

static const Buf *archive_sector(ZCtx *zc, Archive *a, uint64_t idx) {
    for (int i = 0; i < SECTOR_CACHE; i++)
        if (a->cache[i].idx == (int64_t)idx) return &a->cache[i].data;
    Sector *s = &a->cache[a->cache_next];
    a->cache_next = (a->cache_next + 1) % SECTOR_CACHE;
    s->idx = -1; s->data.n = 0;
    const uint8_t *m = a->f.p;
    uint64_t len = a->f.n, p = a->first + idx * a->cs, end = min64(p + a->cs, len);
    static const uint8_t zero6[6] = {0};
    if (idx == 0 && p + 6 <= len && !memcmp(m + p, zero6, 6)) p += 6;
    while (p + 6 <= end) {
        uint32_t lo = rd16(m + p), hi = rd16(m + p + 2), zr = rd16(m + p + 4);
        if (zr == 0) break;
        uint64_t zs = zr & 0x7FFFu, n = (uint64_t)hi << 16 | lo, zn = min64(zs, len - (p + 6));
        const uint8_t *z = m + p + 6;
        if (zr & 0x8000u) {
            static const uint8_t key[8] = { 0x61, 0xD7, 0x11, 0x3C, 0xE5, 0xE8, 0x3A, 0x87 };
            if (zn < zs) return NULL;
            for (uint64_t i = 0; i < zs; i++) zc->xor_buf[i] = z[i] ^ (i < 8 ? key[i] : z[i - 8]);
            z = zc->xor_buf;
        }
        if (buf_reserve(&s->data, s->data.n + n) || inflate_packet(zc, z, zn, s->data.p + s->data.n, n)) return NULL;
        s->data.n += n;
        p += 6 + zs;
    }
    s->idx = (int64_t)idx;
    return &s->data;
}

static int archive_read(ZCtx *zc, Archive *a, const Entry *e, Buf *out) {
    out->n = 0;
    if (!a->compressed) {
        uint64_t s = min64(a->first + e->off, a->f.n), t = min64(s + e->size, a->f.n);
        return buf_put(out, a->f.p + s, t - s);
    }
    if (buf_zeros(out, e->size)) return -1;
    uint64_t off = e->off, end = off + e->size, lo = 0, hi = a->csc;
    while (lo < hi) {
        uint64_t mid = (lo + hi) / 2;
        if (off < a->cs2do[mid]) hi = mid;
        else lo = mid + 1;
    }
    for (uint64_t s = lo ? lo - 1 : 0; s < a->csc && a->cs2do[s] < end; s++) {
        const Buf *sb = archive_sector(zc, a, s);
        if (!sb) return -1;
        uint64_t st = a->cs2do[s], l = max64(st, off), h = min64(st + sb->n, end);
        if (l < h) memcpy(out->p + (l - off), sb->p + (l - st), h - l);
    }
    return 0;
}

static void archive_free(Archive *a) {
    unmap_file(&a->f);
    free(a->path); free(a->cs2do); free(a->e);
    for (int i = 0; i < SECTOR_CACHE; i++) buf_free(&a->cache[i].data);
    memset(a, 0, sizeof *a);
}

// ---- archive ordering (base CPKs, then Update/CPKs patches newest-last; NEVER reads Update2)

static int is_digit(char ch) { return ch >= '0' && ch <= '9'; }
static int cmp_number(const char *a, size_t na, const char *b, size_t nb) {
    while (na && *a == '0') { a++; na--; }
    while (nb && *b == '0') { b++; nb--; }
    if (na != nb) return na < nb ? -1 : 1;
    int r = memcmp(a, b, na);
    return (r > 0) - (r < 0);
}
static int cmp_text(const char *a, size_t na, const char *b, size_t nb) {
    int r = memcmp(a, b, min64(na, nb));
    if (r) return (r > 0) - (r < 0);
    return (na > nb) - (na < nb);
}
static int cmp_natural(const char *a, const char *b) {
    for (;;) {
        size_t ta = 0, tb = 0;
        while (a[ta] && !is_digit(a[ta])) ta++;
        while (b[tb] && !is_digit(b[tb])) tb++;
        int r = cmp_text(a, ta, b, tb);
        if (r) return r;
        a += ta; b += tb;
        if (!*a || !*b) return (*a != 0) - (*b != 0);
        size_t da = 0, db = 0;
        while (is_digit(a[da])) da++;
        while (is_digit(b[db])) db++;
        if ((r = cmp_number(a, da, b, db))) return r;
        a += da; b += db;
    }
}
typedef struct { const char *num[3]; size_t len[3]; const char *suf; size_t nsuf; } PatchVer;
static void patch_ver(const char *n, PatchVer *v) {
    memset(v, 0, sizeof *v);
    v->suf = "";
    for (const char *p = strstr(n, "patch"); p; p = strstr(p + 1, "patch")) {
        const char *q = p + 5;
        PatchVer t = { 0 };
        int k;
        for (k = 0; k < 3; k++) {
            t.num[k] = q;
            while (is_digit(*q)) q++;
            t.len[k] = (size_t)(q - t.num[k]);
            if (!t.len[k] || (k < 2 && *q++ != '_')) break;
        }
        if (k < 3) continue;
        t.suf = q;
        while (*q >= 'a' && *q <= 'z') q++;
        t.nsuf = (size_t)(q - t.suf);
        *v = t;
        return;
    }
}
typedef struct { char *path, *lower; } Cand;
static int cmp_patch(const Cand *a, const Cand *b) {
    PatchVer x, y;
    patch_ver(a->lower, &x); patch_ver(b->lower, &y);
    for (int k = 0; k < 3; k++) {
        int r = cmp_number(x.num[k] ? x.num[k] : "", x.len[k], y.num[k] ? y.num[k] : "", y.len[k]);
        if (r) return r;
    }
    int r = cmp_text(x.suf, x.nsuf, y.suf, y.nsuf);
    return r ? r : cmp_natural(a->lower, b->lower);
}
static int cmp_base(const Cand *a, const Cand *b) { return cmp_natural(a->lower, b->lower); }
typedef struct { Cand *v; int n, cap; } CandList;
static void sort_cands(Cand *v, int n, int (*cmp)(const Cand *, const Cand *)) {
    for (int i = 1; i < n; i++) {
        Cand t = v[i];
        int j = i;
        while (j > 0 && cmp(&v[j - 1], &t) > 0) { v[j] = v[j - 1]; j--; }
        v[j] = t;
    }
}
static int cand_add(CandList *l, StrList *seen, const char *path) {
    char *k = realpath(path, NULL);
    if (!k) k = strdup(path);
    for (int i = 0; i < seen->n; i++) if (!strcmp(seen->v[i], k)) { free(k); return 0; }
    int r = list_push(seen, k);
    free(k);
    if (r) return -1;
    if (l->n == l->cap) {
        int cap = l->cap ? l->cap * 2 : 32;
        Cand *v = realloc(l->v, (size_t)cap * sizeof *v);
        if (!v) return -1;
        l->v = v; l->cap = cap;
    }
    Cand *c = &l->v[l->n];
    c->path = strdup(path); c->lower = strdup(base_name(path));
    if (!c->path || !c->lower) { free(c->path); free(c->lower); return -1; }
    for (char *s = c->lower; *s; s++) *s = (char)lower1((unsigned char)*s);
    l->n++;
    return 0;
}
static int add_cpks(const char *dir, CandList *base, CandList *patch, int all_patch, StrList *seen) {
    if (!is_dir(dir)) return 0;
    StrList names = { 0 };
    int r = list_dir(dir, &names);
    for (int i = 0; r == 0 && i < names.n; i++) {
        const char *n = names.v[i];
        size_t len = strlen(n);
        if (len < 4 || strcasecmp(n + len - 4, ".cpk") != 0) continue;
        if (strncasecmp(n, "HDTextures", 10) == 0 || strncasecmp(n, "HDNormals", 9) == 0 || strncasecmp(n, "PS4Textures", 11) == 0) continue;
        char *p = path_join(dir, n);
        int is_patch = all_patch || strncasecmp(n, "patch", 5) == 0;
        r = p ? cand_add(is_patch ? patch : base, seen, p) : -1;
        free(p);
    }
    list_free(&names);
    return r;
}
static void cands_free(CandList *l) {
    for (int i = 0; i < l->n; i++) { free(l->v[i].path); free(l->v[i].lower); }
    free(l->v); memset(l, 0, sizeof *l);
}

typedef struct { int arch, ent; const char *key; } Ref;
typedef struct {
    Archive *a;
    int na;
    Table files;
    Ref *refs;
    int nrefs, cap;
    Pool pool;
} Fs;

static int fs_add(Fs *fs, int arch, int ent) {
    const char *name = fs->a[arch].e[ent].name;
    char low[1024]; const char *key;
    size_t n = strlen(name);
    char *tmp = n < sizeof low ? low : malloc(n + 1);
    if (!tmp) return -1;
    for (size_t i = 0; i <= n; i++) tmp[i] = (char)lower1((unsigned char)name[i]);
    uint64_t h = name_hash(tmp);
    int i = table_get(&fs->files, h, tmp);
    if (i >= 0) {
        fs->refs[i].arch = arch; fs->refs[i].ent = ent;
    } else {
        if (fs->nrefs == fs->cap) {
            int cap = fs->cap ? fs->cap * 2 : 65536;
            Ref *v = realloc(fs->refs, (size_t)cap * sizeof *v);
            if (!v) goto oom;
            fs->refs = v; fs->cap = cap;
        }
        if (!(key = pool_str(&fs->pool, tmp, n))) goto oom;
        fs->refs[fs->nrefs] = (Ref){ arch, ent, key };
        if (table_put(&fs->files, h, key, fs->nrefs) == -2) goto oom;
        fs->nrefs++;
    }
    if (tmp != low) free(tmp);
    return 0;
oom:
    if (tmp != low) free(tmp);
    return -1;
}

static int fs_open(Fs *fs, const char *romfs_dir) {
    CandList base = { 0 }, patch = { 0 };
    StrList seen = { 0 };
    char *cpks = path_join(romfs_dir, "CPKs");
    char *upd = path_join(romfs_dir, "Update");
    char *updc = upd ? path_join(upd, "CPKs") : NULL;
    int r = (!cpks || !upd || !updc) ? -1 : 0;
    if (!r) r = add_cpks(cpks, &base, &patch, 0, &seen);
    if (!r) r = add_cpks(romfs_dir, &base, &patch, 0, &seen);
    if (!r) r = add_cpks(updc, &base, &patch, 1, &seen);
    if (!r) r = add_cpks(upd, &base, &patch, 1, &seen);
    free(cpks); free(upd); free(updc);
    list_free(&seen);
    if (r) { cands_free(&base); cands_free(&patch); return -1; }
    sort_cands(base.v, base.n, cmp_base);
    sort_cands(patch.v, patch.n, cmp_patch);

    if (!(fs->a = calloc((size_t)(base.n + patch.n) + 1, sizeof *fs->a))) {
        cands_free(&base); cands_free(&patch); return -1;
    }
    for (int i = 0; i < base.n + patch.n; i++) {
        if (atomic_load(&g_cancel)) { r = -2; break; }
        Cand *cd = i < base.n ? &base.v[i] : &patch.v[i - base.n];
        if (strstr(cd->lower, "cutscene")) continue;
        Archive *a = &fs->a[fs->na++];
        for (int k = 0; k < SECTOR_CACHE; k++) a->cache[k].idx = -1;
        a->path = strdup(cd->path); a->is_patch = i >= base.n;
        a->base = base_name(a->path);
        set_msg("Indexing %s...", a->base);
        if (map_file(&a->f, a->path) || archive_index(a, &fs->pool)) { r = -1; break; }
        for (int k = 0; k < a->ne; k++) if (fs_add(fs, fs->na - 1, k)) { r = -1; break; }
        if (r) break;
    }
    cands_free(&base); cands_free(&patch);
    return r;
}

static void fs_free(Fs *fs) {
    for (int i = 0; i < fs->na; i++) archive_free(&fs->a[i]);
    free(fs->a); free(fs->refs);
    table_free(&fs->files);
    pool_free(&fs->pool);
    memset(fs, 0, sizeof *fs);
}

// ---- Switch .tex + Tegra block-linear layout

static int format_bpe(uint32_t fmt) {
    switch (fmt) {
    case 9: case 10: return 8;
    case 11: case 12: return 16;
    default: return 0;
    }
}

typedef struct { int32_t sno; uint32_t fmt, w, h, faces, depth, mlo, mhi, off, size; } TexDef;
static int tex_def(const Buf *d, TexDef *t) {
    if (d->n < TEX_DEF + 0x38) return -1;
    const uint8_t *p = d->p + TEX_DEF;
    t->sno = (int32_t)rd32(p);
    t->fmt = rd32(p + 0x10); t->w = rd32(p + 0x14); t->h = rd32(p + 0x18);
    t->faces = rd32(p + 0x1c); t->depth = rd32(p + 0x20);
    t->mlo = rd32(p + 0x28); t->mhi = rd32(p + 0x2c);
    t->off = rd32(p + 0x30); t->size = rd32(p + 0x34);
    return 0;
}

static uint64_t blocks_of(uint64_t v) { uint64_t b = (v + 3) / 4; return b ? b : 1; }
static uint32_t level_dim(uint32_t v, int lv) { uint32_t r = lv < 32 ? v >> lv : 0; return r ? r : 1; }

static uint64_t bl_block_height(uint64_t rows) {
    uint64_t p = 1;
    while (p < 16 && (p * 2) * 16 < rows * 3) p *= 2;
    return p;
}
typedef struct { uint64_t wb, hb, gx, bh, size; } BlGeom;
static BlGeom bl_geom(uint64_t wb, uint64_t hb, int bpe, uint64_t bh) {
    BlGeom g = { wb, hb, (wb * (uint64_t)bpe + 63) / 64, bh, 0 };
    uint64_t rows = 8 * bh, hpad = (hb + rows - 1) / rows * rows;
    g.size = g.gx * 512 * bh * (hpad / rows);
    return g;
}
static uint64_t bl_y(const BlGeom *g, uint64_t by) {
    uint64_t rows = 8 * g->bh;
    return (by / rows) * (g->gx * 512 * g->bh) + ((by % rows) / 8) * 512 + ((by % 8) / 2) * 64 + (by % 2) * 16;
}
static uint64_t bl_x(const BlGeom *g, uint64_t bx, int bpe) {
    uint64_t xb = bx * (uint64_t)bpe;
    return (xb / 64) * (512 * g->bh) + ((xb % 64) / 32) * 256 + ((xb % 32) / 16) * 32 + (xb % 16);
}
static uint64_t switch_layout(uint32_t w, uint32_t h, int n, int bpe, uint64_t *bh0, uint64_t *at, BlGeom *geom) {
    *bh0 = bl_block_height(blocks_of(h));
    uint64_t pos = 0;
    for (int lv = 0; lv < n; lv++) {
        uint64_t wb = blocks_of(level_dim(w, lv)), hb = blocks_of(level_dim(h, lv));
        uint64_t bh = min64(*bh0, bl_block_height(hb)), align = 512 * bh;
        geom[lv] = bl_geom(wb, hb, bpe, bh);
        pos = (pos + align - 1) / align * align;
        at[lv] = pos;
        pos += geom[lv].size;
    }
    return pos;
}

static int switch_unswizzle_level0(const Buf *d, const TexDef *df, int bpe, uint32_t max_dim, uint32_t *out_w, uint32_t *out_h, Buf *out_blocks) {
    uint64_t pk = TEX_DEF + (uint64_t)df->off;
    if (pk + 0x200 > d->n || memcmp(d->p + pk, "DFvN", 4)) return -1;
    uint32_t w = rd32(d->p + pk + 0x40), h = rd32(d->p + pk + 0x44), levels = rd32(d->p + pk + 0x54);
    if (!levels || w < 64 || w > max_dim || h < 64 || h > max_dim) return -1;
    const uint8_t *data = d->p + pk + 0x200;
    uint64_t avail = d->n > pk + 0x200 ? d->n - (pk + 0x200) : 0;
    uint64_t bh0 = bl_block_height(blocks_of(h));
    uint64_t wb = blocks_of(w), hb = blocks_of(h);
    uint64_t bh = min64(bh0, bl_block_height(hb));
    BlGeom g = bl_geom(wb, hb, bpe, bh);
    if (avail < g.size) return -1;
    out_blocks->n = 0;
    if (buf_zeros(out_blocks, (size_t)(wb * hb * (uint64_t)bpe))) return -1;
    uint64_t *xo = malloc((size_t)wb * sizeof *xo);
    if (!xo) return -1;
    for (uint64_t bx = 0; bx < wb; bx++) xo[bx] = bl_x(&g, bx, bpe);
    for (uint64_t by = 0; by < hb; by++) {
        const uint8_t *row = data + bl_y(&g, by);
        uint8_t *dst = out_blocks->p + by * wb * (uint64_t)bpe;
        for (uint64_t bx = 0; bx < wb; bx++) memcpy(dst + bx * (uint64_t)bpe, row + xo[bx], (size_t)bpe);
    }
    free(xo);
    *out_w = w; *out_h = h;
    return 0;
}

static int build_switch_tex(const Buf *sw, const TexDef *sdf, uint32_t w, uint32_t h, int n, int bpe,
                            const uint8_t *const *lv_blocks, Buf *out) {
    uint64_t at[16], bh0;
    BlGeom geom[16];
    uint64_t pk = TEX_DEF + (uint64_t)sdf->off, size = sdf->size;
    if (n < 1 || n > 16 || size < 0xb8 || pk + size > sw->n) return -1;
    uint64_t total = switch_layout(w, h, n, bpe, &bh0, at, geom);
    const uint8_t *old = sw->p + pk;
    uint64_t old_total = rd32(old + 0x34), headn = min64(size, 0x200), tail_at = 0x200 + old_total;
    uint64_t tailn = tail_at < size ? size - tail_at : 0, pkg = headn + total + tailn;
    if ((total >> 32) || (pkg >> 32)) return -1;
    out->n = 0;
    if (buf_reserve(out, (size_t)(pk + pkg + (sw->n - pk - size)))) return -1;
    buf_put(out, sw->p, (size_t)pk);
    uint8_t *head = out->p + out->n;
    buf_put(out, old, (size_t)headn);
    uint8_t *data = out->p + out->n;
    buf_zeros(out, (size_t)total);
    for (int l = 0; l < n; l++) {
        const BlGeom *g = &geom[l];
        uint64_t *xo = malloc((size_t)g->wb * sizeof *xo);
        if (!xo) return -1;
        for (uint64_t bx = 0; bx < g->wb; bx++) xo[bx] = bl_x(g, bx, bpe);
        for (uint64_t by = 0; by < g->hb; by++) {
            uint8_t *row = data + at[l] + bl_y(g, by);
            const uint8_t *src = lv_blocks[l] + by * g->wb * (uint64_t)bpe;
            for (uint64_t bx = 0; bx < g->wb; bx++) memcpy(row + xo[bx], src + bx * (uint64_t)bpe, (size_t)bpe);
        }
        free(xo);
    }
    if (tailn) buf_put(out, old + tail_at, (size_t)tailn);
    buf_put(out, sw->p + pk + size, (size_t)(sw->n - pk - size));
    wr32(head + 0x34, (uint32_t)total);
    wr32(head + 0x40, w); wr32(head + 0x44, h);
    wr32(head + 0x54, (uint32_t)n);
    wr32(head + 0x58, (uint32_t)total);
    memset(head + 0x60, 0, 0x40);
    for (int l = 1; l < n; l++) wr32(head + 0x60 + 4 * (l - 1), (uint32_t)at[l]);
    wr32(head + 0xa0, (uint32_t)(bit_length(bh0) - 1));
    wr32(head + 0xb4, (uint32_t)total);
    wr32(out->p + TEX_DEF + 0x14, w); wr32(out->p + TEX_DEF + 0x18, h);
    wr32(out->p + TEX_DEF + 0x28, 0); wr32(out->p + TEX_DEF + 0x2c, (uint32_t)(n - 1));
    wr32(out->p + TEX_DEF + 0x34, (uint32_t)pkg);
    return 0;
}

// ---- hotfix CPK v7 writer (flags 2|8, stored deflate packets)

typedef struct { const char *name; uint64_t hash, size, loc; int order; } OutFile;
typedef struct {
    const char *dir;
    const char *prefix;
    int index;
    char *spool_path;
    FILE *spool;
    OutFile *f;
    int nf, cap;
    uint64_t stream, batch, nsect;
    uint32_t crc;
    uint8_t chunk[CPK_PER];
    size_t nchunk;
    Pool names;
} Writer;

static int emit_packet(Writer *w) {
    uint8_t pkt[CPK_CS];
    uint32_t n = (uint32_t)w->nchunk;
    wr16(pkt, n & 0xFFFF); wr16(pkt + 2, n >> 16); wr16(pkt + 4, n + 11);
    pkt[6] = 0x78; pkt[7] = 0x01; pkt[8] = 1;
    wr16(pkt + 9, n); wr16(pkt + 11, n ^ 0xFFFF);
    memcpy(pkt + 13, w->chunk, n);
    uint32_t ad = (uint32_t)adler32(adler32(0, NULL, 0), w->chunk, n);
    pkt[13 + n] = (uint8_t)(ad >> 24); pkt[14 + n] = (uint8_t)(ad >> 16);
    pkt[15 + n] = (uint8_t)(ad >> 8); pkt[16 + n] = (uint8_t)ad;
    if (fwrite(pkt, 1, n + 17, w->spool) != n + 17) return -1;
    w->crc = (uint32_t)crc32(w->crc, pkt, n + 17);
    w->nsect++; w->nchunk = 0;
    return 0;
}
static int stream_put(Writer *w, const uint8_t *d, uint64_t n, int zeros) {
    while (n) {
        size_t k = (size_t)min64(n, CPK_PER - w->nchunk);
        if (zeros) memset(w->chunk + w->nchunk, 0, k);
        else { memcpy(w->chunk + w->nchunk, d, k); d += k; }
        w->nchunk += k; w->stream += k; n -= k;
        if (w->nchunk == CPK_PER && emit_packet(w)) return -1;
    }
    return 0;
}
static char *archive_path(const Writer *w, const char *suffix) {
    char name[64];
    snprintf(name, sizeof name, "%s_%02d.cpk%s", w->prefix ? w->prefix : "HDTextures", w->index, suffix);
    return path_join(w->dir, name);
}
static int writer_add(Writer *w, const char *name, const Buf *d) {
    if (!w->spool) {
        free(w->spool_path);
        if (!(w->spool_path = archive_path(w, ".data.part")) || !(w->spool = fopen(w->spool_path, "w+b"))) return -1;
        setvbuf(w->spool, NULL, _IOFBF, 1 << 20);
    }
    if (w->nf == w->cap) {
        int cap = w->cap ? w->cap * 2 : 4096;
        OutFile *v = realloc(w->f, (size_t)cap * sizeof *v);
        if (!v) return -1;
        w->f = v; w->cap = cap;
    }
    const char *nm = pool_str(&w->names, name, strlen(name));
    if (!nm) return -1;
    if (stream_put(w, NULL, (16 - w->stream % 16) % 16, 1)) return -1;
    w->f[w->nf] = (OutFile){ nm, name_hash(nm), d->n, w->stream, w->nf };
    w->nf++;
    if (stream_put(w, d->p, d->n, 0)) return -1;
    w->batch += d->n;
    return 0;
}

typedef struct { Buf *b; uint32_t cur; int nbits; } BitWriter;
static void bits_put(BitWriter *bw, uint64_t v, int width) {
    for (int i = width - 1; i >= 0; i--) {
        bw->cur = bw->cur << 1 | (uint32_t)(v >> i & 1);
        if (++bw->nbits == 8) {
            uint8_t byte = (uint8_t)bw->cur;
            buf_put(bw->b, &byte, 1);
            bw->cur = 0; bw->nbits = 0;
        }
    }
}
static void bits_end(BitWriter *bw) { if (bw->nbits) bits_put(bw, 0, 8 - bw->nbits); }
static int by_hash(const void *x, const void *y) {
    const OutFile *a = x, *b = y;
    if (a->hash != b->hash) return a->hash < b->hash ? -1 : 1;
    return (a->order > b->order) - (a->order < b->order);
}

static int writer_flush(Writer *w) {
    if (!w->nf) return 0;
    if (w->nchunk && emit_packet(w)) return -1;
    if (fflush(w->spool) || ferror(w->spool)) return -1;
    qsort(w->f, (size_t)w->nf, sizeof *w->f, by_hash);
    for (int i = 1; i < w->nf; i++) if (w->f[i].hash == w->f[i - 1].hash) return -1;
    uint64_t fc = (uint64_t)w->nf, max_size = 0;
    for (int i = 0; i < w->nf; i++) max_size = max64(max_size, w->f[i].size);
    int size_bits = bits_for(max_size), lcount_bits = 1, lindex_bits = bits_for(fc - 1);
    int loc_bits = bits_for(max64(w->stream, 1)), cs_bits = loc_bits, ds_bits = bits_for(w->nsect);
    uint64_t nds = (w->stream + CPK_CS - 1) / CPK_CS;
    Buf t = { 0 };
    BitWriter bw = { &t, 0, 0 };
    for (int i = 0; i < w->nf; i++) {
        bits_put(&bw, w->f[i].hash, 64); bits_put(&bw, w->f[i].size, size_bits);
        bits_put(&bw, 1, lcount_bits); bits_put(&bw, (uint64_t)i, lindex_bits);
    }
    bits_end(&bw);
    for (int i = 0; i < w->nf; i++) bits_put(&bw, w->f[i].loc, loc_bits);
    bits_end(&bw);
    for (uint64_t s = 0; s < w->nsect; s++) bits_put(&bw, s * CPK_PER, cs_bits);
    bits_end(&bw);
    for (uint64_t k = 0; k < nds; k++) bits_put(&bw, k * CPK_CS / CPK_PER, ds_bits);
    bits_end(&bw);
    uint32_t noff = 0;
    for (int i = 0; i < w->nf; i++) {
        uint8_t o[4]; wr32(o, noff); buf_put(&t, o, 4);
        noff += (uint32_t)strlen(w->f[i].name) + 1;
    }
    for (int i = 0; i < w->nf; i++) buf_put(&t, w->f[i].name, strlen(w->f[i].name) + 1);
    uint64_t header_size = 0x48 + t.n;
    header_size += (16 - header_size % 16) % 16;
    uint8_t head[0x48] = { 0 };
    wr32(head, CPK_MAGIC); wr32(head + 4, 7); wr64(head + 8, w->stream); wr32(head + 16, 2 | 8);
    wr32(head + 20, (uint32_t)fc); wr32(head + 24, (uint32_t)fc); wr32(head + 28, (uint32_t)header_size);
    wr32(head + 32, size_bits); wr32(head + 36, lcount_bits); wr32(head + 40, lindex_bits); wr32(head + 44, loc_bits);
    wr32(head + 48, cs_bits); wr32(head + 52, ds_bits); wr32(head + 56, w->crc); wr32(head + 60, 65536);
    wr32(head + 64, CPK_CS);
    buf_zeros(&t, (size_t)(header_size - 0x48 - t.n));
    int r = t.oom ? -1 : 0;
    char *part = archive_path(w, ".part"), *final = archive_path(w, "");
    FILE *f = (r == 0 && part) ? fopen(part, "wb") : NULL;
    if (!f) r = -1;
    if (r == 0) {
        setvbuf(f, NULL, _IOFBF, 1 << 20);
        fwrite(head, 1, sizeof head, f);
        fwrite(t.p, 1, t.n, f);
        rewind(w->spool);
        uint8_t *copy = malloc(1 << 20);
        size_t k;
        int bad = !copy;
        while (!bad && (k = fread(copy, 1, 1 << 20, w->spool)) > 0) bad = fwrite(copy, 1, k, f) != k;
        free(copy);
        bad |= ferror(w->spool) || ferror(f);
        bad |= fclose(f) != 0;
        if (bad || rename(part, final)) r = -1;
    }
    buf_free(&t);
    fclose(w->spool); w->spool = NULL;
    remove(w->spool_path);
    free(part); free(final);
    w->index++; w->nf = 0; w->stream = 0; w->batch = 0; w->nsect = 0; w->crc = 0; w->nchunk = 0;
    pool_free(&w->names);
    return r;
}
static void writer_free(Writer *w) {
    if (w->spool) { fclose(w->spool); remove(w->spool_path); }
    free(w->spool_path); free(w->f);
    pool_free(&w->names);
}

// ---- diffuse texture filter (key is lower-case)

static int is_diffuse_candidate(const char *key) {
    size_t len = strlen(key);
    if (len < 14 || strncmp(key, "textures\\", 9) != 0 || strcmp(key + len - 4, ".tex") != 0) return 0;
    const char *s = key + 9;
    static const char *const deny[] = {
        "_autolm", "cluttermask", "worldmask", "pmamask", "_mask", "_spec",
        "_s01", "_s02", "_s03", "_n01", "_n02", "_n03", "_norm", "_normal", "_nrm",
        "_glow", "_alpha", "_lut", "ui_", "font", "icon", "minimap", "cursor",
        "loading", "portrait", "banner", "sigil", "paperdoll", "stash", "inventory",
        "tooltip", "_shadow", "_caustic", "_fx_", "particle", "colorramp", "_ramp"
    };
    for (size_t i = 0; i < sizeof deny / sizeof deny[0]; i++) {
        if (strstr(s, deny[i])) return 0;
    }
    return 1;
}

static int is_normal_candidate(const char *key) {
    size_t len = strlen(key);
    if (len < 14 || strncmp(key, "textures\\", 9) != 0 || strcmp(key + len - 4, ".tex") != 0) return 0;
    const char *s = key + 9;
    static const char *const norm_tags[] = { "_n01", "_n02", "_n03", "_norm", "_normal", "_nrm" };
    int hit = 0;
    for (size_t i = 0; i < sizeof norm_tags / sizeof norm_tags[0]; i++) {
        if (strstr(s, norm_tags[i])) { hit = 1; break; }
    }
    if (!hit) return 0;
    static const char *const deny[] = { "_autolm", "cluttermask", "worldmask", "pmamask", "ui_", "font", "icon", "_lut" };
    for (size_t i = 0; i < sizeof deny / sizeof deny[0]; i++) {
        if (strstr(s, deny[i])) return 0;
    }
    return 1;
}

static int clear_prefix(const char *romfs_dir, const char *prefix) {
    if (!romfs_dir || !*romfs_dir || !prefix) return 0;
    char *dir = path_join(romfs_dir, "Update2/CPKs");
    if (!dir || !is_dir(dir)) { free(dir); return 0; }
    StrList names = { 0 };
    if (list_dir(dir, &names) != 0) { free(dir); return 0; }
    int removed = 0;
    size_t plen = strlen(prefix);
    for (int i = 0; i < names.n; i++) {
        const char *n = names.v[i];
        if (strncasecmp(n, prefix, plen) != 0) continue;
        char *p = path_join(dir, n);
        if (p && remove(p) == 0) removed++;
        free(p);
    }
    list_free(&names);
    free(dir);
    return removed;
}

static int cmp_ref_key(const void *a, const void *b) {
    return strcmp(((const Ref *)a)->key, ((const Ref *)b)->key);
}

static int max_mip_levels(uint32_t w, uint32_t h) {
    int n = 1;
    while (n < 16 && (w > 1u || h > 1u)) {
        w = w > 1u ? w >> 1 : 1u;
        h = h > 1u ? h >> 1 : 1u;
        n++;
    }
    return n;
}

static void *builder_thread(void *arg) {
    (void)arg;
    const int preset = atomic_load(&g_preset);
    const uint32_t max_dim = (preset == 1) ? 256u : 512u;
    const int vk_mode = (preset == 3) ? 2 : (preset == 2 ? 1 : 0);
    const char *out_prefix = (preset == 3) ? "HDNormals" : "HDTextures";
    char err[256] = {0};
    d3_hdtex_vk_t *vk = d3_hdtex_vk_create(vk_mode ? NULL : g_req_weights, err, sizeof err);
    if (!vk) {
        set_msg("GPU/NPU init failed: %s", err[0] ? err : "Vulkan compute error");
        atomic_store(&g_state, -1);
        pthread_mutex_lock(&g_mu); g_thread_live = 0; pthread_mutex_unlock(&g_mu);
        return NULL;
    }

    Fs fs = { 0 };
    if (fs_open(&fs, g_req_romfs) != 0) {
        d3_hdtex_vk_destroy(vk);
        fs_free(&fs);
        if (atomic_load(&g_cancel)) {
            set_msg("Cancelled");
            atomic_store(&g_state, 3);
        } else {
            set_msg("Failed to index CPK archives");
            atomic_store(&g_state, -1);
        }
        pthread_mutex_lock(&g_mu); g_thread_live = 0; pthread_mutex_unlock(&g_mu);
        return NULL;
    }

    // Collect & sort eligible candidate texture keys
    Ref *cands = malloc((size_t)fs.nrefs * sizeof *cands);
    int ncands = 0;
    if (cands) {
        for (int i = 0; i < fs.nrefs; i++) {
            int ok = (preset == 3)
                ? is_normal_candidate(fs.refs[i].key)
                : (is_diffuse_candidate(fs.refs[i].key) || is_normal_candidate(fs.refs[i].key));
            if (ok) cands[ncands++] = fs.refs[i];
        }
        qsort(cands, (size_t)ncands, sizeof *cands, cmp_ref_key);
    }

    char *out_dir = path_join(g_req_romfs, "Update2/CPKs");
    if (!cands || !out_dir || make_dirs(out_dir)) {
        free(cands); free(out_dir); fs_free(&fs); d3_hdtex_vk_destroy(vk);
        set_msg("Failed to prepare Update2/CPKs");
        atomic_store(&g_state, -1);
        pthread_mutex_lock(&g_mu); g_thread_live = 0; pthread_mutex_unlock(&g_mu);
        return NULL;
    }

    clear_prefix(g_req_romfs, out_prefix);
    if (preset != 3) clear_prefix(g_req_romfs, "HDNormals");
    atomic_store(&g_total, ncands);
    atomic_store(&g_done, 0);
    set_msg(preset == 3 ? "Upscaling 2x normal maps..." : "Upscaling 2x diffuse & normal textures...");

    ZCtx zc = { 0 };
    zc.xor_buf = malloc(0x10000);
    Buf tex = { 0 }, lvl0 = { 0 }, out_tex = { 0 };
    Writer w = { 0 };
    w.dir = out_dir;
    w.prefix = out_prefix;

    uint8_t *lv_bufs[16] = { 0 };
    size_t lv_caps[16] = { 0 }, lv_bytes[16] = { 0 };
    uint64_t t_start = now_ms();
    int built = 0, failed = 0, aborted = 0;

    for (int i = 0; i < ncands; i++) {
        if (atomic_load(&g_cancel)) { aborted = 1; break; }
        Archive *arc = &fs.a[cands[i].arch];
        const Entry *en = &arc->e[cands[i].ent];
        int item_norm = (preset == 3) || is_normal_candidate(cands[i].key);
        uint32_t item_max = item_norm ? 512u : max_dim;
        int item_vk_mode = item_norm ? 2 : vk_mode;
        if (archive_read(&zc, arc, en, &tex) == 0) {
            TexDef df;
            int bpe = 0;
            uint32_t sw = 0, sh = 0;
            if (tex_def(&tex, &df) == 0 && df.faces == 1 && df.depth == 1 &&
                (bpe = format_bpe(df.fmt)) > 0 &&
                switch_unswizzle_level0(&tex, &df, bpe, item_max, &sw, &sh, &lvl0) == 0) {
                uint32_t ow = sw * 2u, oh = sh * 2u;
                int nlv = max_mip_levels(ow, oh);
                int mem_ok = 1;
                for (int lv = 0; lv < nlv; lv++) {
                    uint64_t wb = blocks_of(level_dim(ow, lv)), hb = blocks_of(level_dim(oh, lv));
                    size_t need = (size_t)(wb * hb * (uint64_t)bpe);
                    lv_bytes[lv] = need;
                    if (need > lv_caps[lv]) {
                        free(lv_bufs[lv]);
                        lv_bufs[lv] = malloc(need);
                        lv_caps[lv] = lv_bufs[lv] ? need : 0;
                    }
                    if (!lv_bufs[lv]) { mem_ok = 0; break; }
                }
                if (mem_ok &&
                    d3_hdtex_vk_upscale(vk, df.fmt, sw, sh, lvl0.p, lvl0.n,
                                        (void *const *)lv_bufs, lv_bytes, nlv, item_vk_mode) == 0 &&
                    build_switch_tex(&tex, &df, ow, oh, nlv, bpe, (const uint8_t *const *)lv_bufs, &out_tex) == 0) {
                    if (writer_add(&w, en->name, &out_tex) == 0) {
                        built++;
                        if (w.batch >= ARCHIVE_BYTES && writer_flush(&w) != 0) { aborted = -1; break; }
                    } else { aborted = -1; break; }
                }
            }
        }
        atomic_store(&g_done, i + 1);
        uint64_t el_ms = now_ms() - t_start;
        if (el_ms >= 500 && i >= 4) {
            double rate = (double)(i + 1) * 1000.0 / (double)el_ms;
            int tps10 = (int)(rate * 10.0 + 0.5);
            int rem = ncands - (i + 1);
            int eta = rate > 0.05 ? (int)((double)rem / rate + 0.5) : 0;
            atomic_store(&g_tps_x10, tps10);
            atomic_store(&g_eta_sec, eta);
        }
    }

    if (!aborted && writer_flush(&w) != 0) failed = 1;
    if (aborted > 0) {
        writer_free(&w);
        clear_prefix(g_req_romfs, out_prefix);
        set_msg("Cancelled by user");
        atomic_store(&g_state, 3);
    } else if (aborted < 0 || failed) {
        writer_free(&w);
        clear_prefix(g_req_romfs, out_prefix);
        set_msg("Write failed (storage full?)");
        atomic_store(&g_state, -1);
    } else {
        writer_free(&w);
        set_msg("Done: %d %s built in %d s", built, preset == 3 ? "normal maps" : "HD textures",
                (int)((now_ms() - t_start) / 1000ull));
        atomic_store(&g_state, 2);
    }

    for (int lv = 0; lv < 16; lv++) free(lv_bufs[lv]);
    buf_free(&tex); buf_free(&lvl0); buf_free(&out_tex);
    if (zc.z_ready) inflateEnd(&zc.z);
    free(zc.xor_buf);
    free(cands);
    free(out_dir);
    fs_free(&fs);
    d3_hdtex_vk_destroy(vk);
    pthread_mutex_lock(&g_mu); g_thread_live = 0; pthread_mutex_unlock(&g_mu);
    return NULL;
}

int d3_hdtex_start(const char *romfs_dir, const char *weights_path, int preset) {
    if (!romfs_dir || !*romfs_dir || (preset < 2 && (!weights_path || !*weights_path))) return -1;
    pthread_mutex_lock(&g_mu);
    if (g_thread_live || atomic_load(&g_state) == 1) { pthread_mutex_unlock(&g_mu); return -1; }
    snprintf(g_req_romfs, sizeof g_req_romfs, "%s", romfs_dir);
    snprintf(g_req_weights, sizeof g_req_weights, "%s", weights_path ? weights_path : "");
    snprintf(g_msg, sizeof g_msg, "Starting...");
    atomic_store(&g_preset, (preset >= 0 && preset <= 3) ? preset : 0);
    atomic_store(&g_cancel, 0);
    atomic_store(&g_done, 0);
    atomic_store(&g_total, 0);
    atomic_store(&g_tps_x10, 0);
    atomic_store(&g_eta_sec, 0);
    atomic_store(&g_state, 1);
    pthread_t th;
    if (pthread_create(&th, NULL, builder_thread, NULL) == 0) {
        pthread_detach(th);
        g_thread_live = 1;
        pthread_mutex_unlock(&g_mu);
        return 0;
    }
    atomic_store(&g_state, -1);
    snprintf(g_msg, sizeof g_msg, "Thread start failed");
    pthread_mutex_unlock(&g_mu);
    return -1;
}

void d3_hdtex_cancel(void) { atomic_store(&g_cancel, 1); }

void d3_hdtex_status(char *out, size_t outlen) {
    if (!out || !outlen) return;
    char msg[256];
    pthread_mutex_lock(&g_mu);
    snprintf(msg, sizeof msg, "%s", g_msg);
    pthread_mutex_unlock(&g_mu);
    snprintf(out, outlen, "%d|%d|%d|%d|%d|%s",
             atomic_load(&g_state), atomic_load(&g_done), atomic_load(&g_total),
             atomic_load(&g_tps_x10), atomic_load(&g_eta_sec), msg);
}

int d3_hdtex_set_enabled(const char *romfs_dir, int enable) {
    if (!romfs_dir || !*romfs_dir) return -1;
    char *dir = path_join(romfs_dir, "Update2/CPKs");
    if (!dir || !is_dir(dir)) { free(dir); return 0; }
    StrList names = { 0 };
    if (list_dir(dir, &names) != 0) { free(dir); return -1; }
    int rc = 0;
    for (int i = 0; i < names.n; i++) {
        const char *n = names.v[i];
        size_t len = strlen(n);
        if (strncasecmp(n, "HDTextures_", 11) != 0 && strncasecmp(n, "HDNormals_", 10) != 0) continue;
        if (enable && len > 8 && strcasecmp(n + len - 8, ".cpk.off") == 0) {
            char *from = path_join(dir, n);
            char *dst_name = strdup(n);
            if (from && dst_name) {
                dst_name[len - 4] = 0;
                char *to = path_join(dir, dst_name);
                if (!to || rename(from, to) != 0) rc = -1;
                free(to);
            }
            free(from); free(dst_name);
        } else if (!enable && len > 4 && strcasecmp(n + len - 4, ".cpk") == 0) {
            char *from = path_join(dir, n);
            char dst_name[128];
            snprintf(dst_name, sizeof dst_name, "%s.off", n);
            char *to = path_join(dir, dst_name);
            if (!from || !to || rename(from, to) != 0) rc = -1;
            free(from); free(to);
        }
    }
    list_free(&names);
    free(dir);
    return rc;
}

int d3_hdtex_clear(const char *romfs_dir) {
    return clear_prefix(romfs_dir, "HDTextures") + clear_prefix(romfs_dir, "HDNormals");
}

void d3_hdtex_pack_info(const char *romfs_dir, char *out, size_t outlen) {
    if (!out || !outlen) return;
    int active = 0, disabled = 0;
    uint64_t bytes = 0;
    char *dir = romfs_dir ? path_join(romfs_dir, "Update2/CPKs") : NULL;
    if (dir && is_dir(dir)) {
        StrList names = { 0 };
        if (list_dir(dir, &names) == 0) {
            for (int i = 0; i < names.n; i++) {
                const char *n = names.v[i];
                size_t len = strlen(n);
                if (strncasecmp(n, "HDTextures_", 11) != 0 && strncasecmp(n, "HDNormals_", 10) != 0) continue;
                int is_act = len > 4 && strcasecmp(n + len - 4, ".cpk") == 0;
                int is_off = len > 8 && strcasecmp(n + len - 8, ".cpk.off") == 0;
                if (!is_act && !is_off) continue;
                char *p = path_join(dir, n);
                struct stat st;
                if (p && stat(p, &st) == 0) {
                    bytes += (uint64_t)st.st_size;
                    if (is_act) active++; else disabled++;
                }
                free(p);
            }
            list_free(&names);
        }
    }
    free(dir);
    snprintf(out, outlen, "%d|%d|%llu", active, disabled, (unsigned long long)(bytes >> 20));
}
#endif
