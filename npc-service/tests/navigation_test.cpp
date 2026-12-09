#include "map_store.hpp"
#include <fstream>
#include <iostream>
#include <stdexcept>
#include <thread>
using namespace npc;
namespace {
void check(bool value, const char *message) {
    if (!value)
        throw std::runtime_error(message);
}
std::filesystem::path fixture() {
    auto root = std::filesystem::current_path() / "navigation-fixture";
    std::filesystem::create_directories(root);
    npc::pb::NavigationManifest m;
    m.set_schema(1);
    m.set_layer("pedestrian-ground-v1");
    m.set_identity(std::string(64, 'a'));
    m.set_chunk_size(256);
    m.set_min_x(0);
    m.set_min_y(0);
    m.set_max_x(768);
    m.set_max_y(256);
    for (int x = 0; x < 3; ++x) {
        std::string bytes(MapStore::chunk_bytes, 0);
        for (size_t n = 0; n < bytes.size(); n += 4) {
            bytes[n] = 3;
            bytes[n + 1] = 1;
            bytes[n + 2] = 1;
        }
        // A continuous north/south wall at x=260, with one door at y=132.
        if (x == 1)
            for (int y = 0; y < 256; ++y)
                bytes[(y * 256 + 4) * 4 + 2] = y == 132 ? 2 : 0;
        if (x == 0)
            bytes[(20 * 256 + 20) * 4] = 1; // Original furniture removed in the live world.
        auto name = std::to_string(x) + ".nav";
        std::ofstream(root / name, std::ios::binary).write(bytes.data(), bytes.size());
        auto *c = m.add_chunks();
        c->set_x(x);
        c->set_y(0);
        c->set_z(0);
        c->set_file(name);
        c->set_bytes(bytes.size());
        c->set_sha256(sha256(bytes));
    }
    std::ofstream out(root / "manifest.pb", std::ios::binary);
    m.SerializeToOstream(&out);
    return root;
}
npc::pb::NavigationRequest query(int x, int y, int tx, int ty) {
    npc::pb::NavigationRequest r;
    r.set_resident_id("resident");
    r.set_generation(1);
    r.set_action_revision(1);
    r.set_map_id(std::string(64, 'a'));
    r.mutable_start()->set_x(x + .5);
    r.mutable_start()->set_y(y + .5);
    r.mutable_goal()->set_x(tx + .5);
    r.mutable_goal()->set_y(ty + .5);
    return r;
}
void blockEdge(npc::pb::NavigationRequest &r, int x, int y, int tx, int ty) {
    auto *edge = r.add_overlays();
    edge->mutable_from()->set_x(x + .5);
    edge->mutable_from()->set_y(y + .5);
    edge->mutable_to()->set_x(tx + .5);
    edge->mutable_to()->set_y(ty + .5);
    edge->set_action(0);
}
npc::pb::NavigationResult solve(MapStore &map, npc::pb::NavigationRequest r) {
    NavigationSearch search(r, map);
    std::atomic_bool cancel{false};
    auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    while (!search.advance(cancel)) {
        check(std::chrono::steady_clock::now() < deadline, "query never completed");
        if (search.waiting()) {
            check(search.result().state() == "WAITING_MAP",
                  "pending map sample became a blocked result");
            std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
    }
    return search.result();
}
void ready(MapStore &map, int x) {
    MapStore::Tile t;
    auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(2);
    while (map.sample(x, 100, 0, t) != MapStore::State::ready) {
        check(std::chrono::steady_clock::now() < deadline, "chunk never loaded");
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
}
} // namespace
int main() {
    try {
        check(sha256("") == "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
              "SHA empty");
        check(sha256("abc") == "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
              "SHA abc");
        auto root = fixture();
        {
            MapStore map(root / "manifest.pb",
                         MapOptions{2 * MapStore::chunk_bytes, MapStore::chunk_bytes, 1});
            auto blockedGoal = solve(map, query(10, 20, 20, 20));
            check(blockedGoal.state() == "NO_PATH" && blockedGoal.expansions() == 0,
                  "blocked goal must not exhaust the whole search budget");
            auto changed = query(20, 20, 30, 20);
            check(solve(map, changed).state() == "NO_PATH", "blocked original starting tile");
            auto *live = changed.add_tiles();
            *live->mutable_position() = changed.start();
            live->set_walkable(true);
            check(solve(map, changed).state() == "FOUND", "live removed furniture override");
            live->set_walkable(false);
            check(solve(map, changed).state() == "NO_PATH", "live blocked floor override");
            auto result = solve(map, query(250, 128, 270, 128));
            check(result.state() == "FOUND", "seam/door query");
            bool door = false;
            for (const auto &step : result.steps())
                door |= step.action() == 2;
            check(door, "path crossed wall without gate");
            auto again = solve(map, query(250, 128, 270, 128));
            check(again.steps_size() == result.steps_size(), "nondeterministic length");
            for (int n = 0; n < result.steps_size(); ++n)
                check(result.steps(n).SerializeAsString() == again.steps(n).SerializeAsString(),
                      "cache altered path");
            auto boundary = solve(map, query(0, 10, 5, 10));
            check(boundary.state() == "FOUND", "missing neighbor aborted a covered boundary route");
            auto noKnownRoute = query(0, 10, 1, 10);
            blockEdge(noKnownRoute, 0, 10, 1, 10);
            blockEdge(noKnownRoute, 0, 10, 0, 11);
            blockEdge(noKnownRoute, 0, 10, 0, 9);
            auto unknownOnly = solve(map, noKnownRoute);
            check(unknownOnly.state() == "UNAVAILABLE" &&
                      unknownOnly.reason() == "map_coverage_missing",
                  "unreachable search at map edge became a proven no-path result");
            check(solve(map, query(-1, 10, 10, 10)).state() == "UNAVAILABLE",
                  "missing start became blocked");
            check(solve(map, query(10, 10, -1, 10)).state() == "UNAVAILABLE",
                  "missing goal became blocked");
            ready(map, 600);
            check(map.stats().evictions > 0, "cache did not evict");
            ready(map, 100);
            check(map.stats().bytes <= 2 * MapStore::chunk_bytes, "cache unbounded");
            NavigationSearch cancelled(query(10, 10, 100, 100), map);
            std::atomic_bool flag{true};
            check(cancelled.advance(flag) && cancelled.result().state() == "CANCELLED",
                  "cancel query");
            auto wrong = query(10, 10, 100, 100);
            wrong.set_map_id("wrong");
            check(solve(map, wrong).state() == "REJECTED", "map identity");
            auto missing = query(800, 100, 801, 100);
            check(solve(map, missing).state() == "UNAVAILABLE", "missing became blocked");
            auto longRoute = solve(map, query(10, 100, 240, 100));
            check(longRoute.state() == "FOUND" && longRoute.continuation() &&
                      longRoute.steps_size() == 128,
                  "window continuation");
        }
        {
            std::ofstream corrupt(root / "0.nav", std::ios::binary | std::ios::trunc);
            corrupt << "corrupt";
        }
        {
            MapStore map(root / "manifest.pb");
            check(solve(map, query(10, 10, 100, 100)).reason() == "map_corrupt",
                  "corrupt became blocked");
        }
        fixture(); // Restore the healthy start chunk and manifest before corrupting a neighbor.
        {
            std::ofstream corrupt(root / "1.nav", std::ios::binary | std::ios::trunc);
            corrupt << "corrupt";
        }
        {
            MapStore map(root / "manifest.pb");
            auto covered = solve(map, query(255, 100, 250, 100));
            check(covered.state() == "FOUND", "corrupt neighbor aborted a covered route");
            auto corruptGoal = solve(map, query(10, 100, 300, 100));
            check(corruptGoal.state() == "UNAVAILABLE" && corruptGoal.reason() == "map_corrupt",
                  "corrupt goal became blocked");
        }
        std::filesystem::remove_all(root);
        std::cout << "Navigation: checksums, async chunks, seams, door detours, determinism, "
                     "eviction, cancellation, identity, missing/corrupt and continuation passed\n";
    } catch (const std::exception &e) {
        std::cerr << e.what() << '\n';
        return 1;
    }
}
