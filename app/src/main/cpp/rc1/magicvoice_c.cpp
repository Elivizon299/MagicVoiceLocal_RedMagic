#include "magicvoice_c.h"
#include "playout.hpp"
#include "processor.hpp"

#include <algorithm>
#include <array>
#include <mutex>
#include <stdexcept>

using namespace magicvoice;

struct mv_handle {
    explicit mv_handle(const mv_config_v1& c)
        : capacity(c.playout_frames), channels(c.channels),
          dsp({c.sample_rate, c.channels, c.input_frames, c.dsp_output_frames,
               c.process_frame_budget, c.effect_headroom_millidb / 1000.0}),
          playout(c.channels, capacity) {}
    const std::size_t capacity, channels;
    std::mutex operations;
    Processor dsp;
    PlayoutBridge playout;
    std::array<int16_t, 2048> pending{};
    std::size_t offset = 0, frames = 0;
    bool monitor = true;
};

namespace {
static_assert(sizeof(mv_config_v1) == 48 && sizeof(mv_stats_v1) == 48);

mv_status convert(Status status) {
    switch (status) {
    case Status::Ok: return MV_OK;
    case Status::InvalidArgument: return MV_INVALID_ARGUMENT;
    case Status::InvalidState: return MV_INVALID_STATE;
    case Status::WouldBlock: return MV_WOULD_BLOCK;
    case Status::Pending: return MV_PENDING;
    case Status::Busy: return MV_BUSY;
    }
    return MV_INTERNAL;
}

mv_status convert(PlayoutStatus status) {
    switch (status) {
    case PlayoutStatus::Ok: return MV_OK;
    case PlayoutStatus::InvalidArgument: return MV_INVALID_ARGUMENT;
    case PlayoutStatus::Stopped: return MV_STOPPED;
    case PlayoutStatus::Busy: return MV_BUSY;
    case PlayoutStatus::Overflow: return MV_OVERFLOW;
    case PlayoutStatus::WouldBlock: return MV_WOULD_BLOCK;
    case PlayoutStatus::Underrun: return MV_UNDERRUN;
    }
    return MV_INTERNAL;
}

template<typename F>
mv_status locked(mv_handle* handle, F&& call) noexcept {
    if (!handle) return MV_INVALID_ARGUMENT;
    try {
        std::lock_guard lock(handle->operations);
        return call(*handle);
    } catch (...) {
        return MV_INTERNAL;
    }
}
} // namespace

uint32_t mv_api_version() { return MV_API_VERSION; }

mv_status mv_create(const mv_config_v1* c, mv_handle** result) {
    if (!result) return MV_INVALID_ARGUMENT;
    *result = nullptr;
    if (!c || c->size_bytes < sizeof(mv_config_v1) || c->api_version != MV_API_VERSION ||
        c->reserved[0] || c->reserved[1] || c->reserved[2]) return MV_INVALID_ARGUMENT;
    try {
        *result = new mv_handle(*c);
        return MV_OK;
    } catch (const std::invalid_argument&) { return MV_INVALID_ARGUMENT; }
    catch (...) { return MV_INTERNAL; }
}

void mv_destroy(mv_handle* h) { delete h; }

mv_status mv_warm_up(mv_handle* h) {
    return locked(h, [](auto& x) { return convert(x.dsp.warmUp()); });
}
mv_status mv_start(mv_handle* h, uint32_t effect, uint32_t reserve) {
    return locked(h, [&](auto& x) -> mv_status {
        if (reserve > x.capacity || effect > MV_DEMON) return MV_INVALID_ARGUMENT;
        const auto state = x.dsp.start(static_cast<Effect>(effect));
        if (state != Status::Ok) return convert(state);
        if (x.playout.start(reserve)) {
            x.offset = x.frames = 0;
            x.monitor = true;
            return MV_OK;
        }
        x.dsp.stop();
        return MV_INTERNAL;
    });
}
mv_status mv_stop(mv_handle* h) {
    return locked(h, [](auto& x) { x.playout.stop(); x.offset = x.frames = 0; return convert(x.dsp.stop()); });
}
mv_status mv_set_effect(mv_handle* h, uint32_t effect) {
    if (effect > MV_DEMON) return MV_INVALID_ARGUMENT;
    return locked(h, [&](auto& x) { return convert(x.dsp.setEffect(static_cast<Effect>(effect))); });
}
mv_status mv_push(mv_handle* h, const int16_t* pcm, uint32_t frames, uint32_t* accepted) {
    if (!accepted) return MV_INVALID_ARGUMENT;
    *accepted = 0;
    return locked(h, [&](auto& x) {
        const auto result = x.dsp.push(pcm, frames);
        *accepted = static_cast<uint32_t>(result.frames);
        return convert(result.status);
    });
}
namespace {
mv_status flushMonitor(mv_handle& x) {
    if (!x.monitor) { x.offset = x.frames = 0; return MV_OK; }
    if (x.offset == x.frames) return MV_OK;
    const auto result = x.playout.publish(x.pending.data() + x.offset * x.channels,
                                          x.frames - x.offset, true);
    x.offset += result.frames;
    return convert(result.status);
}

mv_status processOne(mv_handle& x, int16_t* tap, uint32_t capacity, uint32_t* produced) {
    const auto flushed = flushMonitor(x);
    if (flushed != MV_OK) return flushed;
    const auto status = x.dsp.process();
    if (status == Status::InvalidState) return MV_INVALID_STATE;
    auto limit = x.pending.size() / x.channels;
    if (tap) limit = std::min<std::size_t>(capacity, limit);
    x.offset = 0;
    x.frames = x.dsp.pop(x.pending.data(), limit).frames;
    if (tap) {
        std::copy_n(x.pending.data(), x.frames * x.channels, tap);
        *produced = static_cast<uint32_t>(x.frames);
    }
    const auto published = flushMonitor(x);
    if (published != MV_OK) return published;
    if (x.dsp.available() || status == Status::WouldBlock) return MV_PENDING;
    return convert(status);
}
}

mv_status mv_process(mv_handle* h) {
    return locked(h, [](auto& x) { return processOne(x, nullptr, 0, nullptr); });
}

mv_status mv_process_tap(mv_handle* h, int16_t* pcm, uint32_t capacity, uint32_t* produced) {
    if (!produced) return MV_INVALID_ARGUMENT;
    *produced = 0;
    if (!pcm || !capacity) return MV_INVALID_ARGUMENT;
    return locked(h, [&](auto& x) { return processOne(x, pcm, capacity, produced); });
}

mv_status mv_disable_monitor(mv_handle* h) {
    return locked(h, [](auto& x) {
        x.monitor = false;
        x.offset = x.frames = 0;
        return MV_OK;
    });
}
mv_status mv_finish(mv_handle* h) {
    return locked(h, [](auto& x) { return convert(x.dsp.finish()); });
}
mv_status mv_render(mv_handle* h, int16_t* pcm, uint32_t frames, uint32_t* from_stream) {
    if (!from_stream) return MV_INVALID_ARGUMENT;
    *from_stream = 0;
    if (!h) return MV_INVALID_ARGUMENT;
    const auto result = h->playout.render(pcm, frames);
    *from_stream = static_cast<uint32_t>(result.frames);
    return convert(result.status);
}
mv_status mv_playout_stats(mv_handle* h, mv_stats_v1* result) {
    if (!h || !result) return MV_INVALID_ARGUMENT;
    const auto stats = h->playout.stats();
    *result = {stats.underrun, stats.overflow, stats.stale, stats.preroll,
               stats.busyReads, stats.busyWrites};
    return MV_OK;
}
