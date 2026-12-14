#pragma once
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// Async on-device 2x AI HD texture pack builder (CPKs -> Update2/CPKs/HDTextures_%02d.cpk or HDNormals_%02d.cpk).
// Preset: 0 = Max Quality (2x Neural diffuse up to 1024px), 1 = Balanced (2x Neural diffuse up to 512px),
//         2 = Fast Full (2x Sharp edge-aware diffuse up to 1024px),
//         3 = Companion Normal Maps (2x Smooth normal maps into HDNormals_%02d.cpk).
// State values: 0 = idle, 1 = indexing/building, 2 = completed, 3 = cancelled, -1 = error.
int d3_hdtex_start(const char *romfs_dir, const char *weights_path, int preset);
void d3_hdtex_cancel(void);

// Formats: "<state>|<done>|<total>|<tex_per_sec_x10>|<eta_sec>|<message>"
void d3_hdtex_status(char *out, size_t outlen);

// Enables or disables an existing pack by renaming HDTextures_*.cpk <-> HDTextures_*.cpk.off.
// Returns 0 on success, -1 on error.
int d3_hdtex_set_enabled(const char *romfs_dir, int enable);

// Removes all HDTextures_*.cpk(.off/.part) archives from <romfs_dir>/Update2/CPKs. Returns removed count.
int d3_hdtex_clear(const char *romfs_dir);

// Formats: "<active_count>|<disabled_count>|<total_mb>"
void d3_hdtex_pack_info(const char *romfs_dir, char *out, size_t outlen);

#ifdef __cplusplus
}
#endif
