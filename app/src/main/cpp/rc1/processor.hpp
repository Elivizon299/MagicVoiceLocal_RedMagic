#pragma once

#include <cstddef>
#include <cstdint>
#include <memory>

namespace magicvoice {

enum class Effect { Original, Deep, High, Demon };
enum class State { Stopped, Running, Finishing, Drained };
enum class Status { Ok, InvalidArgument, InvalidState, WouldBlock, Pending, Busy };

struct Config {
    unsigned rate = 16000;
    unsigned channels = 1;
    std::size_t inputFrames = 4096;
    std::size_t outputFrames = 4096;
    std::size_t processFrameBudget = 1024;
    double effectHeadroomDb = 0;
};

struct Transfer {
    Status status;
    std::size_t frames;
};

struct Stats {
    std::uint64_t inputFrames = 0;
    std::uint64_t outputFrames = 0;
    std::uint64_t clippedSamples = 0;
    std::uint64_t invalidSamples = 0;
    std::uint64_t inputBackpressure = 0;
    std::uint64_t outputBackpressure = 0;
    std::uint64_t shifts = 0;
    std::uint64_t budgetYields = 0;
};

struct Timing {
    std::size_t blockFrames;
    std::size_t engineDelayFrames;
    std::size_t fadeFrames;
};

// Standalone API informed by ABI03. All counts here are PCM16 frames.
// Methods are serialized internally. The caller owns buffers and the lifetime of Processor.
// A lifecycle reset is atomic per call. Multi-call transactions need caller coordination.
// Pending means call process again; WouldBlock means drain output first.
// One process call moves at most processFrameBudget frames and performs at most one shift.
class Processor {
public:
    explicit Processor(Config config);
    ~Processor();

    State state() const;
    Status warmUp();
    Status start(Effect effect = Effect::Original);
    Status stop();
    Status clear();
    Status setEffect(Effect effect);
    Status finish();

    Transfer push(const std::int16_t* interleaved, std::size_t frames);
    Transfer pop(std::int16_t* interleaved, std::size_t capacity);
    Transfer tryPop(std::int16_t* interleaved, std::size_t capacity);
    Status process();
    std::size_t available() const;
    Stats stats() const;
    Timing timing(Effect effect) const;

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};

} // namespace magicvoice
