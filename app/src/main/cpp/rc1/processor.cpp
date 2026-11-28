#include "processor.hpp"
#include <rubberband/RubberBandLiveShifter.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <stdexcept>
#include <mutex>
#include <vector>

namespace magicvoice {
namespace {
using PCM = std::array<std::int16_t, 2>;
using RB = RubberBand::RubberBandLiveShifter;

template<class T>
class Ring {
public:
    explicit Ring(std::size_t capacity) : data_(capacity) {}
    std::size_t size() const { return size_; }
    std::size_t free() const { return data_.size() - size_; }
    void clear() { head_ = size_ = 0; }
    void push(const T& value) {
        if (!free()) throw std::logic_error("internal ring overflow");
        data_[(head_ + size_) % data_.size()] = value;
        ++size_;
    }
    T pop() {
        if (!size_) throw std::logic_error("internal ring underflow");
        const T value = data_[head_];
        head_ = (head_ + 1) % data_.size();
        --size_;
        return value;
    }
private:
    std::vector<T> data_;
    std::size_t head_ = 0;
    std::size_t size_ = 0;
};

Config validate(Config c) {
    constexpr std::size_t maxFrames = 1U << 20;
    if ((c.rate != 16000 && c.rate != 48000) ||
        (c.channels != 1 && c.channels != 2) ||
        !c.inputFrames || !c.outputFrames ||
        c.inputFrames > maxFrames || c.outputFrames > maxFrames ||
        !c.processFrameBudget || c.processFrameBudget > 4096 ||
        !std::isfinite(c.effectHeadroomDb) || c.effectHeadroomDb < 0 ||
        c.effectHeadroomDb > 24)
        throw std::invalid_argument("unsupported PCM16 configuration");
    return c;
}

bool valid(Effect effect) {
    switch (effect) {
    case Effect::Original:
    case Effect::Deep:
    case Effect::High:
    case Effect::Demon: return true;
    }
    return false;
}

struct WetFrame {
    PCM dry;
    std::array<float, 2> wet;
    std::uint64_t index;
};

struct Engine {
    Engine(const Config& c, int semitones, bool preserve)
        : rb(c.rate, c.channels,
             RB::OptionWindowShort | RB::OptionChannelsApart |
             (preserve ? RB::OptionFormantPreserved : RB::OptionFormantShifted)),
          block(rb.getBlockSize()), fade(c.rate / 200),
          input{std::vector<float>(block), std::vector<float>(block)},
          output{std::vector<float>(block), std::vector<float>(block)} {
        if (!block) throw std::runtime_error("Rubber Band returned a zero block size");
        rb.setDebugLevel(0);
        rb.setPitchScale(std::exp2(semitones / 12.0));
        delay = rb.getStartDelay();
        dry = std::make_unique<Ring<PCM>>(delay + block);
    }

    void reset() {
        rb.reset();
        fill = 0;
        fed = generated = frames = 0;
        dry->clear();
    }

    RB rb;
    const std::size_t block, fade;
    std::size_t delay = 0, fill = 0;
    std::uint64_t fed = 0, generated = 0, frames = 0;
    std::array<std::vector<float>, 2> input, output;
    std::unique_ptr<Ring<PCM>> dry;
};

std::int16_t quantize(float value, Stats& stats) {
    constexpr float maximum = 32767.0f / 32768.0f;
    if (!std::isfinite(value)) {
        ++stats.invalidSamples;
        return 0;
    }
    if (value < -1.0f || value > maximum) ++stats.clippedSamples;
    return static_cast<std::int16_t>(
        std::lround(std::clamp(value, -1.0f, maximum) * 32768.0f));
}
} // namespace

struct Processor::Impl {
    explicit Impl(Config config)
        : c(validate(config)), wetGain(static_cast<float>(std::pow(10.0, -c.effectHeadroomDb / 20))),
          input(c.inputFrames), output(c.outputFrames),
          deep(c, -5, true), high(c, 5, true), demon(c, -8, false),
          wet(c.rate / 200 + std::max({deep.block, high.block, demon.block})) {}

    Engine* engine(Effect e) {
        switch (e) {
        case Effect::Original: return nullptr;
        case Effect::Deep: return &deep;
        case Effect::High: return &high;
        case Effect::Demon: return &demon;
        }
        return nullptr;
    }

    void begin() {
        active = requested;
        current = engine(active);
        if (current) current->reset();
    }

    void reset(Effect effect) {
        input.clear();
        output.clear();
        wet.clear();
        stats = {};
        requested = effect;
        closing = false;
        begin();
    }

    void append(Engine& e, const PCM& sample) {
        e.dry->push(sample);
        for (unsigned ch = 0; ch < c.channels; ++ch)
            e.input[ch][e.fill] = sample[ch] / 32768.0f;
        ++e.fill;
        ++e.frames;
    }

    void shift(Engine& e) {
        for (unsigned ch = 0; ch < c.channels; ++ch)
            std::fill(e.input[ch].begin() + e.fill, e.input[ch].end(), 0.0f);
        const float* src[] = {e.input[0].data(), e.input[1].data()};
        float* dst[] = {e.output[0].data(), e.output[1].data()};
        e.rb.shift(src, dst);
        ++stats.shifts;
        for (std::size_t i = 0; i < e.block && e.generated < e.frames; ++i) {
            if (e.fed + i < e.delay) continue;
            wet.push({e.dry->pop(), {dst[0][i], dst[1][i]}, e.generated++});
        }
        e.fed += e.block;
        e.fill = 0;
    }

    Status emitWet(Engine& e, std::size_t& budget) {
        const bool complete = closing && e.generated == e.frames;
        while (wet.size() > (complete ? 0 : e.fade)) {
            if (!output.free()) return blocked();
            if (!budget) return pending();
            --budget;
            const auto sample = wet.pop();
            const auto ramp = [&e](std::uint64_t position) {
                return static_cast<float>(std::min<std::uint64_t>(position, e.fade)) /
                       static_cast<float>(e.fade);
            };
            float weight = ramp(sample.index);
            if (complete)
                weight = std::min(weight, ramp(e.frames - 1 - sample.index));
            PCM result = sample.dry;
            if (weight != 0.0f) {
                for (unsigned ch = 0; ch < c.channels; ++ch) {
                    const float dry = sample.dry[ch] / 32768.0f;
                    result[ch] = quantize(dry + weight * (wetGain * sample.wet[ch] - dry), stats);
                }
            }
            output.push(result);
            ++stats.outputFrames;
        }
        return Status::Ok;
    }

    Status blocked() {
        ++stats.outputBackpressure;
        return Status::WouldBlock;
    }

    Status pending() {
        ++stats.budgetYields;
        return Status::Pending;
    }

    Status process() {
        auto budget = c.processFrameBudget;
        bool shifted = false;
        while (true) {
            if (!current) {
                if (active != requested) {
                    begin();
                    return pending();
                }
                while (input.size()) {
                    if (!output.free()) return blocked();
                    if (!budget) return pending();
                    --budget;
                    output.push(input.pop());
                    ++stats.outputFrames;
                }
                if (state == State::Finishing) state = State::Drained;
                return Status::Ok;
            }

            auto& e = *current;
            if (active != requested) closing = true;
            const auto emitted = emitWet(e, budget);
            if (emitted != Status::Ok) return emitted;

            if (closing && e.generated == e.frames) {
                closing = false;
                if (active != requested) {
                    begin();
                    return pending();
                }
                if (state == State::Finishing && !input.size()) {
                    state = State::Drained;
                    return Status::Ok;
                }
                begin();
                return pending();
            }

            if (!closing) {
                while (input.size() && e.fill < e.block) {
                    if (!budget) return pending();
                    --budget;
                    append(e, input.pop());
                }
                if (e.fill < e.block) {
                    if (state != State::Finishing) return Status::Ok;
                    closing = true;
                    continue;
                }
            }
            if (shifted) return pending();
            shift(e);
            shifted = true;
        }
    }

    Transfer pop(std::int16_t* samples, std::size_t capacity) {
        if (state == State::Stopped) return {Status::InvalidState, 0};
        if (!samples && capacity) return {Status::InvalidArgument, 0};
        const auto count = std::min(capacity, output.size());
        for (std::size_t i = 0; i < count; ++i) {
            const auto frame = output.pop();
            std::copy_n(frame.begin(), c.channels, samples + i * c.channels);
        }
        return {Status::Ok, count};
    }

    mutable std::mutex mutex;
    const Config c;
    const float wetGain;
    Ring<PCM> input, output;
    Engine deep, high, demon;
    Ring<WetFrame> wet;
    State state = State::Stopped;
    Effect active = Effect::Original, requested = Effect::Original;
    Engine* current = nullptr;
    bool closing = false;
    Stats stats;
};

Processor::Processor(Config config) : impl_(std::make_unique<Impl>(config)) {}
Processor::~Processor() = default;

State Processor::state() const {
    std::lock_guard lock(impl_->mutex);
    return impl_->state;
}

Status Processor::warmUp() {
    std::lock_guard lock(impl_->mutex);
    if (impl_->state != State::Stopped) return Status::InvalidState;
    for (const auto effect : {Effect::Deep, Effect::High, Effect::Demon}) {
        auto& engine = *impl_->engine(effect);
        engine.reset();
        for (unsigned channel = 0; channel < impl_->c.channels; ++channel)
            for (std::size_t i = 0; i < engine.block; ++i)
                engine.input[channel][i] = static_cast<float>(int(i % 31) - 15) / 256.0f;
        const float* input[] = {engine.input[0].data(), engine.input[1].data()};
        float* output[] = {engine.output[0].data(), engine.output[1].data()};
        for (unsigned i = 0; i < 12; ++i) engine.rb.shift(input, output);
        engine.reset();
    }
    return Status::Ok;
}

Status Processor::start(Effect effect) {
    std::lock_guard lock(impl_->mutex);
    if (!valid(effect)) return Status::InvalidArgument;
    if (impl_->state != State::Stopped) return Status::InvalidState;
    impl_->reset(effect);
    impl_->state = State::Running;
    return Status::Ok;
}

Status Processor::stop() {
    std::lock_guard lock(impl_->mutex);
    impl_->reset(Effect::Original);
    impl_->state = State::Stopped;
    return Status::Ok;
}

Status Processor::clear() {
    std::lock_guard lock(impl_->mutex);
    if (impl_->state != State::Running) return Status::InvalidState;
    impl_->reset(impl_->requested);
    return Status::Ok;
}

Status Processor::setEffect(Effect effect) {
    std::lock_guard lock(impl_->mutex);
    if (!valid(effect)) return Status::InvalidArgument;
    if (impl_->state != State::Running) return Status::InvalidState;
    impl_->requested = effect;
    return Status::Ok;
}

Status Processor::finish() {
    std::lock_guard lock(impl_->mutex);
    if (impl_->state != State::Running) return Status::InvalidState;
    impl_->state = State::Finishing;
    return Status::Ok;
}

Transfer Processor::push(const std::int16_t* samples, std::size_t frames) {
    std::lock_guard lock(impl_->mutex);
    if (impl_->state != State::Running) return {Status::InvalidState, 0};
    if (!samples && frames) return {Status::InvalidArgument, 0};
    auto& p = *impl_;
    const auto count = std::min(frames, p.input.free());
    for (std::size_t i = 0; i < count; ++i) {
        PCM frame{};
        std::copy_n(samples + i * p.c.channels, p.c.channels, frame.begin());
        p.input.push(frame);
    }
    p.stats.inputFrames += count;
    if (count == frames) return {Status::Ok, count};
    ++p.stats.inputBackpressure;
    return {Status::WouldBlock, count};
}

Transfer Processor::pop(std::int16_t* samples, std::size_t capacity) {
    std::lock_guard lock(impl_->mutex);
    return impl_->pop(samples, capacity);
}

Transfer Processor::tryPop(std::int16_t* samples, std::size_t capacity) {
    std::unique_lock lock(impl_->mutex, std::try_to_lock);
    if (!lock.owns_lock()) return {Status::Busy, 0};
    return impl_->pop(samples, capacity);
}

Status Processor::process() {
    std::lock_guard lock(impl_->mutex);
    if (impl_->state == State::Stopped) return Status::InvalidState;
    if (impl_->state == State::Drained) return Status::Ok;
    return impl_->process();
}

std::size_t Processor::available() const {
    std::lock_guard lock(impl_->mutex);
    return impl_->output.size();
}
Stats Processor::stats() const {
    std::lock_guard lock(impl_->mutex);
    return impl_->stats;
}

Timing Processor::timing(Effect effect) const {
    std::lock_guard lock(impl_->mutex);
    if (!valid(effect)) throw std::invalid_argument("invalid effect");
    auto* engine = impl_->engine(effect);
    if (!engine) return {};
    return {engine->block, engine->delay, engine->fade};
}
} // namespace magicvoice
