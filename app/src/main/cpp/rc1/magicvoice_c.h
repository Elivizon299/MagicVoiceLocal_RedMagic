#ifndef MAGICVOICE_C_H
#define MAGICVOICE_C_H

#include <stdint.h>

#if defined(__GNUC__)
#define MV_PUBLIC __attribute__((visibility("default")))
#else
#define MV_PUBLIC
#endif

#ifdef __cplusplus
extern "C" {
#endif

#define MV_API_VERSION UINT32_C(1)

typedef struct mv_handle mv_handle;
typedef int32_t mv_status;
enum {
    MV_OK = 0, MV_INVALID_ARGUMENT = 1, MV_INVALID_STATE = 2,
    MV_WOULD_BLOCK = 3, MV_PENDING = 4, MV_BUSY = 5,
    MV_UNDERRUN = 6, MV_OVERFLOW = 7, MV_STOPPED = 8, MV_INTERNAL = 9
};
enum { MV_ORIGINAL = 0, MV_DEEP = 1, MV_HIGH = 2, MV_DEMON = 3 };

typedef struct mv_config_v1 {
    uint32_t size_bytes;
    uint32_t api_version;
    uint32_t sample_rate;
    uint32_t channels;
    uint32_t input_frames;
    uint32_t dsp_output_frames;
    uint32_t playout_frames;
    uint32_t process_frame_budget;
    uint32_t effect_headroom_millidb;
    uint32_t reserved[3];
} mv_config_v1;

typedef struct mv_stats_v1 {
    uint64_t underrun_frames, overflow_frames, stale_frames, preroll_frames;
    uint64_t busy_reads, busy_writes;
} mv_stats_v1;

/* All counts are frames. PCM16 is interleaved in the handle's channel order.
 * This standalone API has its own contract. One consumer calls mv_render.
 * The handle must outlive all ongoing calls. No call retains caller buffers. */
MV_PUBLIC uint32_t mv_api_version(void);
MV_PUBLIC mv_status mv_create(const mv_config_v1* config, mv_handle** result);
MV_PUBLIC void mv_destroy(mv_handle* handle);
MV_PUBLIC mv_status mv_warm_up(mv_handle* handle);
MV_PUBLIC mv_status mv_start(mv_handle* handle, uint32_t effect, uint32_t reserve_frames);
MV_PUBLIC mv_status mv_stop(mv_handle* handle);
MV_PUBLIC mv_status mv_set_effect(mv_handle* handle, uint32_t effect);
MV_PUBLIC mv_status mv_push(mv_handle* handle, const int16_t* pcm, uint32_t frames,
                            uint32_t* accepted);
/* MV_WOULD_BLOCK means the retained packet needs space in the monitor ring. */
MV_PUBLIC mv_status mv_process(mv_handle* handle);
/* Copies each newly produced packet once, before monitor publication.
 * A caller using the tap should consistently use it for every process call. */
MV_PUBLIC mv_status mv_process_tap(mv_handle* handle, int16_t* pcm, uint32_t capacity,
                                   uint32_t* produced);
/* Abandons monitor delivery for this session while keeping DSP/tap active. */
MV_PUBLIC mv_status mv_disable_monitor(mv_handle* handle);
MV_PUBLIC mv_status mv_finish(mv_handle* handle);
/* Writes frames of PCM for valid arguments, including silence for missing,
 * preroll or stopped frames. 'from_stream' excludes synthesized silence. */
MV_PUBLIC mv_status mv_render(mv_handle* handle, int16_t* pcm, uint32_t frames,
                              uint32_t* from_stream);
MV_PUBLIC mv_status mv_playout_stats(mv_handle* handle, mv_stats_v1* result);

#ifdef __cplusplus
}
#endif
#endif
