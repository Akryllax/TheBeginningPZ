#include "map_store.hpp"
#include <algorithm>
#include <cmath>
#include <map>
#include <queue>
#include <tuple>

namespace npc {
namespace {
using Clock = std::chrono::steady_clock;
using Position = std::pair<int, int>;
constexpr int tile_pending = -1;
constexpr int tile_unavailable = -2;
double distance(Position a, Position b) {
    return std::hypot(a.first - b.first, a.second - b.second);
}
double heuristic(Position a, Position b) {
    double dx = std::abs(a.first - b.first), dy = std::abs(a.second - b.second);
    return std::max(dx, dy) + (std::sqrt(2.) - 1.) * std::min(dx, dy);
}
Position position(const pb::Point &p) {
    return std::isfinite(p.x()) && std::isfinite(p.y()) && std::abs(p.x()) <= 100000 &&
                   std::abs(p.y()) <= 100000
               ? Position{int(std::floor(p.x())), int(std::floor(p.y()))}
               : Position{};
}
void point(pb::Point *p, Position at) {
    p->set_x(at.first + 0.5);
    p->set_y(at.second + 0.5);
    p->set_z(0);
}
} // namespace
struct NavigationSearch::Impl {
    struct Open {
        double f, g;
        Position at;
        bool operator<(const Open &b) const {
            return std::tuple(std::llround(f * 1000000), -g, at) >
                   std::tuple(std::llround(b.f * 1000000), -b.g, b.at);
        }
    };
    MapStore &map;
    pb::NavigationRequest request;
    pb::NavigationResult result;
    Position start, goal;
    std::priority_queue<Open> open;
    std::map<Position, double> scores;
    std::map<Position, std::pair<Position, unsigned>> parents;
    std::map<std::pair<Position, Position>, unsigned> overlays;
    std::map<Position, bool> live_tiles;
    Clock::time_point created = Clock::now(), waiting_since{};
    bool done{}, waiting{}, unknown{}, missing_coverage{}, corrupt_data{}, prefetched{},
        start_checked{}, goal_checked{};
    Impl(const pb::NavigationRequest &r, MapStore &m)
        : map(m), request(r), start(position(r.start())), goal(position(r.goal())) {
        result.set_resident_id(r.resident_id());
        result.set_generation(r.generation());
        result.set_action_revision(r.action_revision());
        result.set_plan_revision(r.plan_revision());
        result.set_overlay_revision(r.overlay_revision());
        result.set_map_id(r.map_id());
        result.set_state("SOLVING");
        auto valid = [](const pb::Point &p) {
            return std::isfinite(p.x()) && std::isfinite(p.y()) && std::abs(p.x()) <= 100000 &&
                   std::abs(p.y()) <= 100000 && p.z() == 0;
        };
        if (!valid(r.start()) || !valid(r.goal()) || r.resident_id().empty() ||
            r.resident_id().size() > 128 || r.map_id() != m.identity() || r.overlays_size() > 256 ||
            r.tiles_size() > 32) {
            finish("REJECTED", "navigation_request");
            return;
        }
        for (const auto &e : r.overlays()) {
            if (!valid(e.from()) || !valid(e.to()) ||
                distance(position(e.from()), position(e.to())) > 1.5 || e.action() > 2) {
                finish("REJECTED", "overlay_invalid");
                return;
            }
            overlays[{position(e.from()), position(e.to())}] = e.action();
        }
        for (const auto &tile : r.tiles()) {
            if (!valid(tile.position())) {
                finish("REJECTED", "live_tile_invalid");
                return;
            }
            live_tiles[position(tile.position())] = tile.walkable();
        }
        scores[start] = 0;
        open.push({heuristic(start, goal), 0, start});
    }
    void finish(const char *state, const char *reason) {
        done = true;
        waiting = false;
        result.set_state(state);
        result.set_reason(reason);
    }
    void finishUnavailable() {
        if (corrupt_data)
            finish("UNAVAILABLE", "map_corrupt");
        else if (missing_coverage)
            finish("UNAVAILABLE", "map_coverage_missing");
        else
            finish("UNAVAILABLE", "map_tiles_unknown");
    }
    int tile(Position at, MapStore::Tile &value) {
        auto state = map.sample(at.first, at.second, 0, value, request.speculative());
        if (state == MapStore::State::waiting || state == MapStore::State::busy)
            return tile_pending;
        if (state != MapStore::State::ready) {
            if (state == MapStore::State::corrupt)
                corrupt_data = true;
            else
                missing_coverage = true;
            return tile_unavailable;
        }
        if (auto live = live_tiles.find(at); live != live_tiles.end())
            value.flags = live->second ? 3 : 1;
        if (!(value.flags & 1))
            unknown = true;
        return (value.flags & 3) == 3 ? 1 : 0;
    }
    int cardinal(Position from, Position to) {
        if (auto it = overlays.find({from, to}); it != overlays.end())
            return it->second;
        MapStore::Tile a, b;
        int fa = tile(from, a), fb = tile(to, b);
        if (fa == tile_pending || fb == tile_pending)
            return tile_pending;
        if (fa != 1 || fb != 1)
            return 0;
        unsigned edge = to.first > from.first     ? b.west
                        : to.first < from.first   ? a.west
                        : to.second > from.second ? b.north
                                                  : a.north;
        return edge <= 2 ? edge : 0;
    }
    int edge(Position from, Position to) {
        if (from.first == to.first || from.second == to.second)
            return cardinal(from, to);
        Position h{to.first, from.second}, v{from.first, to.second};
        bool pending = false;
        for (int leg : {cardinal(from, h), cardinal(from, v), cardinal(h, to), cardinal(v, to)}) {
            if (leg == tile_pending)
                pending = true;
            else if (leg != 1)
                return 0;
        }
        if (pending)
            return tile_pending;
        if (auto it = overlays.find({from, to}); it != overlays.end())
            return it->second == 1 ? 1 : 0;
        return 1;
    }
    void found(Position last) {
        std::vector<std::pair<Position, unsigned>> route{{last, 1}};
        while (last != start) {
            auto parent = parents.at(last);
            route.back().second = parent.second;
            last = parent.first;
            route.push_back({last, 1});
        }
        std::reverse(route.begin(), route.end());
        result.set_continuation(route.size() > 128);
        for (size_t i = 0; i < std::min<size_t>(128, route.size()); ++i) {
            auto *step = result.add_steps();
            point(step->mutable_position(), route[i].first);
            step->set_action(route[i].second);
        }
        finish("FOUND", "");
    }
    bool advance(const std::atomic_bool &cancelled) {
        if (done)
            return true;
        auto began = Clock::now();
        if (cancelled) {
            finish("CANCELLED", "cancelled");
            return true;
        }
        if (began - created > std::chrono::seconds(30)) {
            finish("TIMEOUT", "preparation_deadline");
            return true;
        }
        if (!prefetched) {
            // Bounded speculative read-ahead around the current and next execution window.
            // sample() refuses speculative eviction; these reads cannot displace active data.
            for (Position center : {start, goal})
                for (int dy = -1; dy <= 1; ++dy)
                    for (int dx = -1; dx <= 1; ++dx) {
                        MapStore::Tile ignored;
                        map.sample(center.first + dx * 256, center.second + dy * 256, 0, ignored,
                                   true);
                    }
            prefetched = true;
        }
        bool was_waiting = waiting;
        waiting = false;
        for (unsigned poll = 0; poll < 256; ++poll) {
            if (poll % 64 == 0 && cancelled) {
                finish("CANCELLED", "cancelled");
                break;
            }
            if (open.empty()) {
                if (unknown || missing_coverage || corrupt_data)
                    finishUnavailable();
                else
                    finish("NO_PATH", "exhausted");
                break;
            }
            if (result.expansions() >= 8192 || scores.size() >= 16384) {
                finish("BUDGET_EXHAUSTED", "search_limit");
                break;
            }
            if (!start_checked) {
                MapStore::Tile start_tile;
                int traversable = tile(start, start_tile);
                if (traversable == tile_pending) {
                    waiting = true;
                    break;
                }
                if (traversable == tile_unavailable) {
                    finishUnavailable();
                    break;
                }
                if (!traversable) {
                    if (unknown)
                        finishUnavailable();
                    else
                        finish("NO_PATH", "start_not_walkable");
                    break;
                }
                start_checked = true;
            }
            if (!goal_checked) {
                MapStore::Tile goal_tile;
                int traversable = tile(goal, goal_tile);
                if (traversable == tile_pending) {
                    waiting = !done;
                    break;
                }
                if (traversable == tile_unavailable) {
                    finishUnavailable();
                    break;
                }
                if (!traversable) {
                    if (unknown)
                        finishUnavailable();
                    else
                        finish("NO_PATH", "goal_not_walkable");
                    break;
                }
                goal_checked = true;
            }
            auto current = open.top();
            if (current.g != scores[current.at]) {
                open.pop();
                result.set_expansions(result.expansions() + 1);
                continue;
            }
            MapStore::Tile value;
            int floor = tile(current.at, value);
            if (floor == tile_pending) {
                waiting = !done;
                break;
            }
            if (floor != 1) {
                open.pop();
                continue;
            }
            if (current.at == goal) {
                found(current.at);
                break;
            }
            constexpr int directions[8][2] = {{1, 0}, {0, 1},  {-1, 0}, {0, -1},
                                              {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
            int edges[8]{};
            bool pending = false;
            for (int d = 0; d < 8; ++d) {
                edges[d] = edge(current.at, {current.at.first + directions[d][0],
                                             current.at.second + directions[d][1]});
                if (edges[d] == tile_pending)
                    pending = true;
            }
            if (pending) {
                waiting = !done;
                break;
            }
            open.pop();
            result.set_expansions(result.expansions() + 1);
            for (int d = 0; d < 8; ++d)
                if (edges[d]) {
                    Position next{current.at.first + directions[d][0],
                                  current.at.second + directions[d][1]};
                    double score = current.g + distance(current.at, next) + (edges[d] == 2 ? 1 : 0);
                    auto prev = scores.find(next);
                    if (prev != scores.end() && prev->second <= score)
                        continue;
                    scores[next] = score;
                    parents[next] = {current.at, unsigned(edges[d])};
                    open.push({score + heuristic(next, goal), score, next});
                }
        }
        auto now = Clock::now();
        result.set_solve_ms(result.solve_ms() +
                            std::chrono::duration<double, std::milli>(now - began).count());
        if (waiting) {
            if (!was_waiting)
                waiting_since = now;
            if (now - waiting_since > std::chrono::seconds(5))
                finish("TIMEOUT", "map_wait_deadline");
            else
                result.set_state("WAITING_MAP");
        } else {
            if (was_waiting)
                result.set_map_wait_ms(
                    result.map_wait_ms() +
                    std::chrono::duration<double, std::milli>(now - waiting_since).count());
            if (!done)
                result.set_state("SOLVING");
        }
        if (!done && result.solve_ms() > 2000)
            finish("TIMEOUT", "solve_deadline");
        return done;
    }
};
NavigationSearch::NavigationSearch(const pb::NavigationRequest &r, MapStore &m)
    : impl_(std::make_unique<Impl>(r, m)) {}
NavigationSearch::~NavigationSearch() = default;
bool NavigationSearch::advance(const std::atomic_bool &cancelled) {
    return impl_->advance(cancelled);
}
const pb::NavigationResult &NavigationSearch::result() const {
    return impl_->result;
}
bool NavigationSearch::waiting() const {
    return impl_->waiting;
}
} // namespace npc
