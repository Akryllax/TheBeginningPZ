#include "map_store.hpp"
#include <algorithm>
#include <bit>
#include <condition_variable>
#include <deque>
#include <fstream>
#include <iomanip>
#include <map>
#include <mutex>
#include <sstream>
#include <thread>
#include <tuple>

namespace npc {
std::string sha256(std::string_view bytes) {
    constexpr uint32_t k[] = {
        0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4,
        0xab1c5ed5, 0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe,
        0x9bdc06a7, 0xc19bf174, 0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f,
        0x4a7484aa, 0x5cb0a9dc, 0x76f988da, 0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7,
        0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967, 0x27b70a85, 0x2e1b2138, 0x4d2c6dfc,
        0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85, 0xa2bfe8a1, 0xa81a664b,
        0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070, 0x19a4c116,
        0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7,
        0xc67178f2};
    std::array<uint32_t, 8> h{0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
                              0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19};
    const uint64_t bits = bytes.size() * 8;
    const size_t blocks = (bytes.size() + 9 + 63) / 64;
    for (size_t block = 0; block < blocks; ++block) {
        uint32_t w[64]{};
        for (size_t i = 0; i < 64; ++i) {
            size_t offset = block * 64 + i;
            uint8_t b = offset < bytes.size()    ? static_cast<uint8_t>(bytes[offset])
                        : offset == bytes.size() ? 128
                                                 : 0;
            if (offset >= blocks * 64 - 8)
                b = bits >> (8 * (blocks * 64 - 1 - offset));
            w[i / 4] |= uint32_t(b) << (24 - 8 * (i % 4));
        }
        for (int i = 16; i < 64; ++i)
            w[i] = w[i - 16] +
                   (std::rotr(w[i - 15], 7) ^ std::rotr(w[i - 15], 18) ^ (w[i - 15] >> 3)) +
                   w[i - 7] +
                   (std::rotr(w[i - 2], 17) ^ std::rotr(w[i - 2], 19) ^ (w[i - 2] >> 10));
        auto [a, b, c, d, e, f, g, hh] = h;
        for (int i = 0; i < 64; ++i) {
            uint32_t t1 = hh + (std::rotr(e, 6) ^ std::rotr(e, 11) ^ std::rotr(e, 25)) +
                          ((e & f) ^ (~e & g)) + k[i] + w[i];
            uint32_t t2 = (std::rotr(a, 2) ^ std::rotr(a, 13) ^ std::rotr(a, 22)) +
                          ((a & b) ^ (a & c) ^ (b & c));
            hh = g;
            g = f;
            f = e;
            e = d + t1;
            d = c;
            c = b;
            b = a;
            a = t1 + t2;
        }
        std::array<uint32_t, 8> v{a, b, c, d, e, f, g, hh};
        for (int i = 0; i < 8; ++i)
            h[i] += v[i];
    }
    std::ostringstream out;
    out << std::hex << std::setfill('0');
    for (auto v : h)
        out << std::setw(8) << v;
    return out.str();
}
struct MapStore::Impl {
    struct Entry {
        pb::NavigationChunk info;
        State state{State::busy};
        std::string data;
        uint64_t touched{};
        bool queued{};
    };
    mutable std::mutex mutex;
    std::condition_variable changed;
    std::map<std::tuple<int, int, int>, Entry> entries;
    std::deque<Entry *> queue;
    std::vector<std::thread> workers;
    pb::NavigationManifest manifest;
    std::filesystem::path root;
    MapOptions options;
    MapStats stats;
    uint64_t clock{};
    bool stop{};
    Impl(const std::filesystem::path &file, MapOptions o)
        : root(std::filesystem::canonical(file.parent_path())), options(o) {
        if (o.cache_bytes < chunk_bytes || o.io_bytes < chunk_bytes || o.io_threads < 1 ||
            o.io_threads > 2)
            throw std::runtime_error("navigation_cache_configuration");
        if (std::filesystem::file_size(file) > 4 * 1024 * 1024)
            throw std::runtime_error("navigation_manifest_size");
        std::ifstream input(file, std::ios::binary);
        if (!manifest.ParseFromIstream(&input) || manifest.schema() != 1 ||
            manifest.layer() != "pedestrian-ground-v1" || manifest.chunk_size() != width ||
            manifest.identity().size() != 64 || manifest.chunks_size() > 4096 ||
            manifest.chunks_size() == 0 || manifest.min_x() >= manifest.max_x() ||
            manifest.min_y() >= manifest.max_y())
            throw std::runtime_error("navigation_manifest_invalid");
        for (const auto &info : manifest.chunks()) {
            auto relative = std::filesystem::path(info.file());
            if (relative.empty() || relative.is_absolute() || info.bytes() != chunk_bytes ||
                info.sha256().size() != 64 || info.z() != 0)
                throw std::runtime_error("navigation_chunk_descriptor");
            for (const auto &part : relative)
                if (part == "..")
                    throw std::runtime_error("navigation_chunk_escape");
            auto [it, ok] = entries.emplace(std::tuple(info.x(), info.y(), info.z()), Entry{});
            if (!ok)
                throw std::runtime_error("navigation_chunk_duplicate");
            it->second.info = info;
        }
        for (unsigned i = 0; i < o.io_threads; ++i)
            workers.emplace_back([this] { load(); });
    }
    ~Impl() {
        {
            std::lock_guard lock(mutex);
            stop = true;
        }
        changed.notify_all();
        for (auto &t : workers)
            t.join();
    }
    void load() {
        while (true) {
            Entry *entry;
            {
                std::unique_lock lock(mutex);
                changed.wait(lock, [&] { return stop || !queue.empty(); });
                if (stop)
                    return;
                entry = queue.front();
                queue.pop_front();
            }
            std::string bytes;
            bool valid = false;
            try {
                auto file = std::filesystem::canonical(root / entry->info.file());
                auto relative = file.lexically_relative(root);
                bool inside = !relative.empty() && !relative.is_absolute();
                for (const auto &part : relative)
                    if (part == "..")
                        inside = false;
                if (inside && std::filesystem::is_regular_file(file) &&
                    std::filesystem::file_size(file) == chunk_bytes) {
                    bytes.resize(chunk_bytes);
                    std::ifstream in(file, std::ios::binary);
                    valid = bool(in.read(bytes.data(), bytes.size())) &&
                            sha256(bytes) == entry->info.sha256();
                    if (valid)
                        for (size_t n = 0; n < bytes.size(); n += stride)
                            if (static_cast<unsigned char>(bytes[n]) > 3 ||
                                static_cast<unsigned char>(bytes[n + 1]) > 5 ||
                                static_cast<unsigned char>(bytes[n + 2]) > 5 || bytes[n + 3] != 0) {
                                valid = false;
                                break;
                            }
                }
            } catch (const std::exception &) {
                valid = false;
            }
            {
                std::lock_guard lock(mutex);
                stats.loading_bytes -= chunk_bytes;
                entry->queued = false;
                if (valid) {
                    entry->data = std::move(bytes);
                    entry->state = State::ready;
                    ++stats.loads;
                } else {
                    stats.bytes -= chunk_bytes;
                    entry->state = State::corrupt;
                    ++stats.errors;
                }
            }
        }
    }
};
MapStore::MapStore(const std::filesystem::path &p, MapOptions o)
    : impl_(std::make_unique<Impl>(p, o)) {}
MapStore::~MapStore() = default;
const std::string &MapStore::identity() const {
    return impl_->manifest.identity();
}
MapStats MapStore::stats() const {
    std::lock_guard lock(impl_->mutex);
    return impl_->stats;
}
MapStore::State MapStore::sample(int x, int y, int z, Tile &out, bool speculative) {
    auto &i = *impl_;
    std::lock_guard lock(i.mutex);
    if (x < i.manifest.min_x() || y < i.manifest.min_y() || x >= i.manifest.max_x() ||
        y >= i.manifest.max_y() || z != 0)
        return State::missing;
    int cx = x >= 0 ? x / width : (x - width + 1) / width,
        cy = y >= 0 ? y / width : (y - width + 1) / width;
    auto found = i.entries.find({cx, cy, z});
    if (found == i.entries.end())
        return State::missing;
    auto &e = found->second;
    e.touched = ++i.clock;
    if (e.state == State::ready) {
        ++i.stats.hits;
        size_t at = ((y - cy * width) * width + x - cx * width) * stride;
        out = {uint8_t(e.data[at]), uint8_t(e.data[at + 1]), uint8_t(e.data[at + 2])};
        return State::ready;
    }
    if (e.state == State::waiting && !speculative) {
        // Promote queued read-ahead when an active path actually needs the chunk.
        // A loader already reading it remains the sole owner of that I/O operation.
        auto queued = std::find(i.queue.begin(), i.queue.end(), &e);
        if (queued != i.queue.end()) {
            i.queue.erase(queued);
            i.queue.push_front(&e);
        }
    }
    if (e.state == State::corrupt || e.state == State::waiting)
        return e.state;
    ++i.stats.misses;
    if (i.stats.loading_bytes + chunk_bytes > i.options.io_bytes)
        return State::busy;
    while (i.stats.bytes + chunk_bytes > i.options.cache_bytes) {
        auto victim = i.entries.end();
        for (auto it = i.entries.begin(); it != i.entries.end(); ++it)
            if (it->second.state == State::ready &&
                (victim == i.entries.end() || it->second.touched < victim->second.touched))
                victim = it;
        if (victim == i.entries.end() || speculative)
            return State::busy;
        std::string{}.swap(victim->second.data);
        victim->second.state = State::busy;
        i.stats.bytes -= chunk_bytes;
        ++i.stats.evictions;
    }
    e.state = State::waiting;
    e.queued = true;
    i.stats.bytes += chunk_bytes;
    i.stats.loading_bytes += chunk_bytes;
    if (speculative)
        i.queue.push_back(&e);
    else
        i.queue.push_front(&e);
    i.changed.notify_one();
    return State::waiting;
}
} // namespace npc
