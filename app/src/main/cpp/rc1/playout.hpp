#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <mutex>
#include <vector>

namespace magicvoice {

enum class PlayoutStatus { Ok, Stopped, Busy, Overflow, WouldBlock, Underrun, InvalidArgument };
struct PlayoutTransfer { PlayoutStatus status; std::size_t frames; };
struct PlayoutStats {
    std::uint64_t underrun, overflow, stale, preroll, busyReads, busyWrites;
};

// One publisher and one consumer. Control methods may run concurrently with both.
// Destroy only after all readers, publishers and control callers have joined.
class PlayoutBridge {
public:
    PlayoutBridge(unsigned channels, std::size_t capacityFrames);
    bool start(std::size_t reserveFrames);
    void stop();
    // Overflow drops the tail of this packet and advances its stream timeline.
    PlayoutTransfer publish(const std::int16_t* pcm, std::size_t frames, bool retainTail = false) noexcept;
    // Always fills the supplied PCM buffer, using silence for preroll and missing frames.
    PlayoutTransfer render(std::int16_t* pcm, std::size_t frames) noexcept;
    PlayoutStats stats() const noexcept;

private:
    struct Frame { std::uint64_t position; std::int16_t pcm[2]; };
    void reset(std::size_t reserve);

    const unsigned channels_;
    const std::size_t capacity_;
    std::vector<Frame> ring_;
    std::mutex control_;
    std::atomic<bool> running_{false};
    std::atomic_flag publishing_ = ATOMIC_FLAG_INIT;
    std::atomic_flag consuming_ = ATOMIC_FLAG_INIT;
    alignas(64) std::atomic<std::uint64_t> write_{0};
    alignas(64) std::atomic<std::uint64_t> read_{0};
    std::uint64_t nextPublish_ = 0, nextRender_ = 0;
    std::size_t reserve_ = 0;
    std::atomic<std::uint64_t> underrun_{0}, overflow_{0}, stale_{0}, preroll_{0};
    std::atomic<std::uint64_t> busyReads_{0}, busyWrites_{0};
};
} // namespace magicvoice
