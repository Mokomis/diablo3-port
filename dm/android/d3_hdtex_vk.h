#pragma once
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct d3_hdtex_vk d3_hdtex_vk_t;

// Creates a standalone Vulkan 1.1 compute upscaler using weights at `weights_path` (SR2X).
// Returns NULL on failure and writes a short error to `err`.
d3_hdtex_vk_t *d3_hdtex_vk_create(const char *weights_path, char *err, size_t errlen);
void d3_hdtex_vk_destroy(d3_hdtex_vk_t *ctx);

// Upscales row-major Switch BC level-0 blocks (`fmt` 9/10=BC1, 11=BC2, 12=BC3; `src_w`x`src_h`) by 2x
// and generates a full row-major BC mipmap chain down to 1x1 into `out_levels_blocks[0..out_levels-1]`.
// If `mode` == 0 runs 2x Neural SR, == 1 runs Fast Sharp, == 2 runs Smooth Normal Map 2x.
// Caller allocates `out_levels_blocks[lv]` sized for `blocks_of(lw, lh) * bpe`.
// `out_levels` must equal `max_mip_levels(src_w*2, src_h*2)` (capped at 16).
// Returns 0 on success, -1 on error.
int d3_hdtex_vk_upscale(d3_hdtex_vk_t *ctx, uint32_t fmt, uint32_t src_w, uint32_t src_h,
                        const void *src_blocks, size_t src_bytes,
                        void *const *out_levels_blocks, const size_t *out_levels_bytes, int out_levels,
                        int mode);

#ifdef __cplusplus
}
#endif
