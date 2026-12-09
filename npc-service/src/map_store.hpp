#pragma once
#include "planner.hpp"
#include <array>
#include <atomic>
#include <chrono>
#include <functional>
#include <span>

namespace npc {
/** Original SHA-256 implementation for immutable local navigation artifact verification. */
std::string sha256(std::string_view bytes);
struct MapOptions {
    size_t cache_bytes{64 * 1024 * 1024}, io_bytes{8 * 1024 * 1024};
    unsigned io_threads{1};
};
struct MapStats {
    uint64_t hits{}, misses{}, loads{}, evictions{}, errors{}, bytes{}, loading_bytes{};
};
/** Shared byte-bounded navigation cache. Only its I/O threads touch chunk files. */
class MapStore {
  public:
    static constexpr int width = 256, stride = 4;
    static constexpr size_t chunk_bytes = width * width * stride;
    enum class State { ready, waiting, missing, corrupt, busy };
    struct Tile {
        uint8_t flags{}, north{}, west{};
    };
    explicit MapStore(const std::filesystem::path &manifest, MapOptions options = {});
    ~MapStore();
    MapStore(const MapStore &) = delete;
    MapStore &operator=(const MapStore &) = delete;
    /** Never waits for disk. A miss deduplicates/schedules a bounded asynchronous load. */
    State sample(int x, int y, int z, Tile &out, bool speculative = false);
    const std::string &identity() const;
    MapStats stats() const;

  private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};
/** Resumable deterministic A*: map misses yield the job, never block a solver. */
class NavigationSearch {
  public:
    NavigationSearch(const pb::NavigationRequest &, MapStore &);
    ~NavigationSearch();
    /** At most 256 queue polls; cancelled queries cannot return executable results. */
    bool advance(const std::atomic_bool &cancelled);
    const pb::NavigationResult &result() const;
    bool waiting() const;

  private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};
} // namespace npc
