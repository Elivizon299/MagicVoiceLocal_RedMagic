#include "playout.hpp"

#include <algorithm>
#include <limits>
#include <stdexcept>
#include <thread>

namespace magicvoice {
namespace {
static_assert(std::atomic<std::uint64_t>::is_always_lock_free);
static_assert(std::atomic<bool>::is_always_lock_free);
constexpr std::size_t maxCapacity = 1U << 20;

std::size_t validate(unsigned channels, std::size_t capacity) {
    if ((channels != 1 && channels != 2) || !capacity || capacity > maxCapacity)
        throw std::invalid_argument("invalid playout configuration");
    return capacity;
}

struct ReleaseFlag {
    std::atomic_flag& flag;
    ~ReleaseFlag() { flag.clear(std::memory_order_release); }
};

void acquireControl(std::atomic_flag& flag) {
    while (flag.test_and_set(std::memory_order_acquire)) std::this_thread::yield();
}
} // namespace

PlayoutBridge::PlayoutBridge(unsigned channels, std::size_t capacityFrames)
    : channels_(channels), capacity_(validate(channels, capacityFrames)), ring_(capacity_) {}

void PlayoutBridge::reset(std::size_t reserve) {
    acquireControl(publishing_);
    const ReleaseFlag releasePublisher{publishing_};
    acquireControl(consuming_);
    const ReleaseFlag releaseConsumer{consuming_};
    nextPublish_ = nextRender_ = 0;
    reserve_ = reserve;
    write_.store(0, std::memory_order_relaxed);
    read_.store(0, std::memory_order_relaxed);
}

bool PlayoutBridge::start(std::size_t reserveFrames) {
    std::lock_guard lock(control_);
    if (running_.load(std::memory_order_acquire) || reserveFrames > capacity_) return false;
    reset(reserveFrames);
    underrun_.store(0, std::memory_order_relaxed);
    overflow_.store(0, std::memory_order_relaxed);
    stale_.store(0, std::memory_order_relaxed);
    preroll_.store(0, std::memory_order_relaxed);
    busyReads_.store(0, std::memory_order_relaxed);
    busyWrites_.store(0, std::memory_order_relaxed);
    running_.store(true, std::memory_order_release);
    return true;
}

void PlayoutBridge::stop() {
    std::lock_guard lock(control_);
    running_.store(false, std::memory_order_release);
    reset(0);
}

PlayoutTransfer PlayoutBridge::publish(const std::int16_t* pcm, std::size_t frames, bool retainTail) noexcept {
    if ((!pcm && frames) || frames > maxCapacity) return {PlayoutStatus::InvalidArgument, 0};
    if (publishing_.test_and_set(std::memory_order_acquire)) {
        busyWrites_.fetch_add(1, std::memory_order_relaxed);
        return {PlayoutStatus::Busy, 0};
    }
    const ReleaseFlag release{publishing_};
    if (!running_.load(std::memory_order_acquire)) return {PlayoutStatus::Stopped, 0};
    const auto w = write_.load(std::memory_order_relaxed);
    const auto r = read_.load(std::memory_order_acquire);
    if (frames > std::numeric_limits<std::uint64_t>::max() - nextPublish_)
        return {PlayoutStatus::InvalidArgument, 0};
    const auto count = std::min<std::size_t>(frames, capacity_ - (w - r));
    for (std::size_t i = 0; i < count; ++i) {
        auto& frame = ring_[(w + i) % capacity_];
        frame.position = nextPublish_ + i;
        std::copy_n(pcm + i * channels_, channels_, frame.pcm);
    }
    nextPublish_ += retainTail ? count : frames;
    write_.store(w + count, std::memory_order_release);
    if (count == frames) return {PlayoutStatus::Ok, count};
    if (retainTail) return {PlayoutStatus::WouldBlock, count};
    overflow_.fetch_add(frames - count, std::memory_order_relaxed);
    return {PlayoutStatus::Overflow, count};
}

PlayoutTransfer PlayoutBridge::render(std::int16_t* pcm, std::size_t frames) noexcept {
    if ((!pcm && frames) || frames > maxCapacity) return {PlayoutStatus::InvalidArgument, 0};
    if (!frames) return {PlayoutStatus::Ok, 0};
    std::fill_n(pcm, frames * channels_, std::int16_t{0});
    if (consuming_.test_and_set(std::memory_order_acquire)) {
        busyReads_.fetch_add(1, std::memory_order_relaxed);
        return {PlayoutStatus::Busy, 0};
    }
    const ReleaseFlag release{consuming_};
    if (!running_.load(std::memory_order_acquire)) return {PlayoutStatus::Stopped, 0};
    const auto silence = std::min(reserve_, frames);
    reserve_ -= silence;
    preroll_.fetch_add(silence, std::memory_order_relaxed);
    if (silence == frames) return {PlayoutStatus::Ok, 0};
    if (frames - silence > std::numeric_limits<std::uint64_t>::max() - nextRender_)
        return {PlayoutStatus::InvalidArgument, 0};
    const auto old = read_.load(std::memory_order_relaxed);
    const auto w = write_.load(std::memory_order_acquire);
    auto r = old;
    auto high = w;
    while (r < high) {
        const auto middle = r + (high-r)/2;
        if (ring_[middle % capacity_].position < nextRender_) r = middle + 1;
        else high = middle;
    }
    stale_.fetch_add(r-old, std::memory_order_relaxed);
    std::size_t valid = 0;
    const auto end = nextRender_ + frames - silence;
    while (r < w) {
        const auto& frame = ring_[r % capacity_];
        if (frame.position >= end) break;
        const auto offset = silence + frame.position - nextRender_;
        std::copy_n(frame.pcm, channels_, pcm + offset * channels_);
        ++r;
        ++valid;
    }
    nextRender_ = end;
    read_.store(r, std::memory_order_release);
    const auto missing = frames - silence - valid;
    underrun_.fetch_add(missing, std::memory_order_relaxed);
    return {missing ? PlayoutStatus::Underrun : PlayoutStatus::Ok, valid};
}

PlayoutStats PlayoutBridge::stats() const noexcept {
    return {underrun_.load(std::memory_order_relaxed), overflow_.load(std::memory_order_relaxed),
            stale_.load(std::memory_order_relaxed), preroll_.load(std::memory_order_relaxed),
            busyReads_.load(std::memory_order_relaxed), busyWrites_.load(std::memory_order_relaxed)};
}
} // namespace magicvoice
