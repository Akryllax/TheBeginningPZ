#include "map_store.hpp"
#include "planner.hpp"
#include <algorithm>
#include <arpa/inet.h>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstring>
#include <deque>
#include <fcntl.h>
#include <fstream>
#include <future>
#include <iostream>
#include <map>
#include <mutex>
#include <poll.h>
#include <signal.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <thread>
#include <unistd.h>

namespace npc {
namespace {
using Clock = std::chrono::steady_clock;
volatile sig_atomic_t stopping = 0;
void stop_signal(int) {
    stopping = 1;
}
struct Result {
    pb::Plan plan;
    bool deferred{};
    pb::NavigationResult navigation;
    std::string reason;
};
struct Job {
    std::shared_ptr<const pb::ObservationBatch> batch;
    std::shared_ptr<const RoadGraph> graph;
    size_t resident{}, bytes{};
    uint64_t request{};
    std::string key;
    bool speculative{}, started{};
    std::unique_ptr<NavigationSearch> search;
    std::atomic_bool cancelled{false};
    std::promise<Result> promise;
    pb::NavigationResult progress;
    Clock::time_point submitted = Clock::now(), ready = Clock::now();
};
/** Fixed shared solver pool. Waiting map queries return their worker after each slice. */
class Pool {
    std::mutex mutex_;
    std::condition_variable available_;
    std::deque<std::shared_ptr<Job>> queue_;
    std::map<std::string, std::shared_ptr<Job>> latest_;
    std::vector<std::thread> workers_;
    bool stopping_{};
    size_t admitted_{}, bytes_{};
    unsigned speculative_limit_{};
    unsigned speculative_admitted_{};
    RoadGraphCache roads_;
    MapStore *map_;
    std::future<Result> admit(std::shared_ptr<Job> job) {
        auto future = job->promise.get_future();
        std::lock_guard lock(mutex_);
        if (auto prev = latest_.find(job->key); prev != latest_.end())
            prev->second->cancelled = true;
        if (admitted_ >= 128 || bytes_ + job->bytes > 16 * 1024 * 1024 ||
            (job->speculative && speculative_admitted_ >= speculative_limit_)) {
            Result result;
            result.deferred = true;
            result.reason = job->speculative && speculative_limit_ == 0 ? "speculation_disabled"
                                                                        : "admission_limit";
            if (job->search) {
                result.navigation = job->search->result();
                result.navigation.set_state("BUSY");
                result.navigation.set_reason(result.reason);
            }
            job->promise.set_value(std::move(result));
            return future;
        }
        latest_[job->key] = job;
        ++admitted_;
        bytes_ += job->bytes;
        if (job->speculative)
            ++speculative_admitted_;
        queue_.push_back(job);
        available_.notify_all();
        return future;
    }

  public:
    unsigned speculative_limit() const {
        return speculative_limit_;
    }
    std::shared_ptr<const RoadGraph> roads(const pb::ObservationBatch &batch) {
        return roads_.get(batch);
    }
    MapStore *map() const {
        return map_;
    }
    Pool(unsigned count, unsigned speculative_jobs, const std::filesystem::path &directory,
         MapStore *map)
        : speculative_limit_(speculative_jobs), map_(map) {
        std::vector<std::unique_ptr<Planner>> planners;
        for (unsigned i = 0; i < count; ++i)
            planners.push_back(std::make_unique<Planner>(directory));
        for (auto &planner : planners)
            workers_.emplace_back([this, planner = std::move(planner)] {
                while (true) {
                    std::shared_ptr<Job> job;
                    {
                        std::unique_lock lock(mutex_);
                        while (!job && !stopping_) {
                            auto now = Clock::now();
                            auto chosen = queue_.end();
                            for (auto it = queue_.begin(); it != queue_.end(); ++it) {
                                if ((*it)->ready > now && !(*it)->cancelled)
                                    continue;
                                if (chosen == queue_.end() ||
                                    ((*chosen)->speculative && !(*it)->speculative) ||
                                    now - (*it)->submitted > std::chrono::seconds(5))
                                    chosen = it;
                                if (chosen != queue_.end() && !(*chosen)->speculative)
                                    break;
                            }
                            if (chosen != queue_.end()) {
                                job = *chosen;
                                queue_.erase(chosen);
                            } else
                                available_.wait_for(lock, std::chrono::milliseconds(5));
                        }
                        if (stopping_)
                            return;
                    }
                    Result result;
                    bool complete = true;
                    try {
                        if (!job->started &&
                            Clock::now() - job->submitted > std::chrono::seconds(5)) {
                            result.deferred = true;
                            if (job->search) {
                                result.navigation = job->search->result();
                                result.navigation.set_state("TIMEOUT");
                                result.navigation.set_reason("queue_deadline");
                            }
                        } else if (job->search) {
                            job->started = true;
                            complete = job->search->advance(job->cancelled);
                            if (complete)
                                result.navigation = job->search->result();
                        } else if (!job->cancelled)
                            result.plan = planner->plan(
                                *job->batch, job->batch->residents(job->resident), job->graph);
                    } catch (const std::exception &e) {
                        result.deferred = true;
                        if (job->search) {
                            result.navigation = job->search->result();
                            result.navigation.set_state("FAILED");
                            result.navigation.set_reason(e.what());
                        }
                    }
                    result.deferred = result.deferred || job->cancelled;
                    {
                        std::lock_guard lock(mutex_);
                        if (job->search)
                            job->progress = job->search->result();
                        if (!complete && !stopping_) {
                            job->ready = Clock::now() + (job->search->waiting()
                                                             ? std::chrono::milliseconds(5)
                                                             : std::chrono::milliseconds(0));
                            queue_.push_back(job);
                            available_.notify_one();
                            continue;
                        }
                        auto found = latest_.find(job->key);
                        if (found != latest_.end() && found->second == job)
                            latest_.erase(found);
                        --admitted_;
                        bytes_ -= job->bytes;
                        if (job->speculative)
                            --speculative_admitted_;
                        // Complete the future under the same lock as the idle transition. A
                        // reconnect drain cannot observe zero until this terminal result exists.
                        job->promise.set_value(std::move(result));
                    }
                    available_.notify_all();
                }
            });
    }
    ~Pool() {
        {
            std::lock_guard lock(mutex_);
            stopping_ = true;
            for (auto &[_, job] : latest_)
                job->cancelled = true;
        }
        available_.notify_all();
        for (auto &worker : workers_)
            worker.join();
    }
    void cancel_all() {
        std::lock_guard lock(mutex_);
        for (auto &[_, job] : latest_)
            job->cancelled = true;
        available_.notify_all();
    }
    bool wait_speculative_idle(std::chrono::milliseconds timeout) {
        std::unique_lock lock(mutex_);
        return available_.wait_for(lock, timeout, [this] { return speculative_admitted_ == 0; });
    }
    void cancel(uint64_t request) {
        std::lock_guard lock(mutex_);
        for (auto &[_, job] : latest_)
            if (job->request == request)
                job->cancelled = true;
        available_.notify_all();
    }
    std::future<Result> submit(std::shared_ptr<const pb::ObservationBatch> batch, size_t resident,
                               std::shared_ptr<const RoadGraph> graph, uint64_t request) {
        auto job = std::make_shared<Job>();
        job->key = "goal:" + batch->residents(resident).id();
        job->bytes = batch->ByteSizeLong();
        job->batch = std::move(batch);
        job->resident = resident;
        job->graph = std::move(graph);
        job->request = request;
        return admit(job);
    }
    std::future<Result> future_plan(std::shared_ptr<const pb::ObservationBatch> batch,
                                    std::shared_ptr<const RoadGraph> graph, uint64_t request,
                                    const pb::FuturePlanRequest &query) {
        auto job = std::make_shared<Job>();
        job->key = "future:" + query.guard().source().resident_id();
        job->request = request;
        job->bytes = batch->ByteSizeLong() + query.ByteSizeLong();
        job->batch = std::move(batch);
        job->resident = 0;
        job->graph = std::move(graph);
        job->speculative = true;
        return admit(job);
    }
    std::future<Result> navigate(const pb::NavigationRequest &request, uint64_t wire) {
        auto job = std::make_shared<Job>();
        job->key = (request.speculative() ? "prefetch:" : "path:") + request.resident_id();
        job->request = wire;
        job->bytes = request.ByteSizeLong();
        job->speculative = request.speculative();
        job->search = std::make_unique<NavigationSearch>(request, *map_);
        return admit(job);
    }
    pb::NavigationResult progress(uint64_t request) {
        std::lock_guard lock(mutex_);
        for (const auto &[_, job] : latest_)
            if (job->request == request)
                return job->progress;
        return {};
    }
    std::pair<size_t, size_t> occupancy() {
        std::lock_guard lock(mutex_);
        return {queue_.size(), admitted_ - queue_.size()};
    }
};
struct Pending {
    uint64_t request{}, revision{};
    bool navigation{}, future_plan{};
    pb::FuturePlanGuard future_guard;
    Clock::time_point start, last_progress = Clock::now();
    std::vector<std::future<Result>> futures;
};
struct Session {
    int fd{-1};
    bool greeted{}, independent{}, navigation{}, future_plans{};
    std::string epoch, input;
    uint64_t last_request{}, last_revision{};
    std::deque<std::string> output;
    size_t output_offset{};
    std::deque<Pending> pending;
    Clock::time_point connected = Clock::now(), partial_started = Clock::now();
    ~Session() {
        if (fd >= 0)
            close(fd);
    }
};
pb::Envelope response(const std::string &world, const Session &session, uint64_t request) {
    pb::Envelope out;
    out.set_protocol_version(1);
    out.set_world(world);
    out.set_server_epoch(session.epoch);
    out.set_request_id(request);
    return out;
}
bool enqueue(Session &session, const pb::Envelope &envelope) {
    const size_t size = envelope.ByteSizeLong();
    if (size == 0 || size > kMaxFrame || session.output.size() >= 128)
        return false;
    size_t buffered = size + 4;
    for (const auto &frame : session.output)
        buffered += frame.size();
    if (buffered > 16 * 1024 * 1024)
        return false;
    uint32_t prefix = htonl(static_cast<uint32_t>(size));
    std::string data(reinterpret_cast<const char *>(&prefix), 4);
    envelope.AppendToString(&data);
    session.output.push_back(std::move(data));
    return true;
}
bool status(Session &s, const std::string &world, uint64_t request, const char *health,
            const std::string &detail, Pool &pool, unsigned workers) {
    auto envelope = response(world, s, request);
    envelope.mutable_status()->set_health(health);
    envelope.mutable_status()->set_detail(detail);
    const auto [queued, active] = pool.occupancy();
    envelope.mutable_status()->set_queue(queued);
    envelope.mutable_status()->set_active_workers(active);
    envelope.mutable_status()->set_workers(workers);
    if (pool.map()) {
        const auto m = pool.map()->stats();
        auto *v = envelope.mutable_status();
        v->set_map_hits(m.hits);
        v->set_map_misses(m.misses);
        v->set_map_loads(m.loads);
        v->set_map_evictions(m.evictions);
        v->set_map_cache_bytes(m.bytes);
        v->set_map_loading_bytes(m.loading_bytes);
        v->set_map_errors(m.errors);
    }
    return enqueue(s, envelope);
}
bool valid_future_plan(const pb::FuturePlanRequest &request, std::string &reason) {
    const auto fail = [&](std::string message) {
        reason = std::move(message);
        return false;
    };
    if (!request.has_guard() || !request.has_candidate() || !request.guard().has_source() ||
        !request.guard().has_predicted_terminal())
        return fail("future_plan_context");
    const auto &guard = request.guard();
    const auto &source = guard.source();
    const auto &predicted = guard.predicted_terminal();
    auto signature_ok = [](const pb::FuturePlanSignature &signature) {
        if (signature.resident_id().empty() || signature.resident_id().size() > 128 ||
            signature.generation() == 0 || !signature.has_expected_origin())
            return false;
        const auto &p = signature.expected_origin();
        return std::isfinite(p.x()) && std::isfinite(p.y()) && p.x() >= 0 && p.y() >= 0 &&
               p.x() <= 100000 && p.y() <= 100000 && p.z() >= -32 && p.z() <= 32;
    };
    if (!signature_ok(source) || !signature_ok(predicted) ||
        source.resident_id() != predicted.resident_id() ||
        source.generation() != predicted.generation() ||
        source.facts_revision() > predicted.facts_revision() ||
        source.plan_revision() > predicted.plan_revision() ||
        guard.predecessor_action_id().empty() || guard.predecessor_action_id().size() > 160)
        return fail("future_plan_guard");
    const auto &batch = request.candidate();
    if (batch.residents_size() != 1)
        return fail("future_plan_resident_count");
    const auto &resident = batch.residents(0);
    if (resident.id() != predicted.resident_id() ||
        resident.generation() != predicted.generation() ||
        resident.revision() != predicted.facts_revision() ||
        resident.plan_revision() != predicted.plan_revision() || !resident.has_position() ||
        resident.position().x() != predicted.expected_origin().x() ||
        resident.position().y() != predicted.expected_origin().y() ||
        resident.position().z() != predicted.expected_origin().z())
        return fail("future_plan_candidate_mismatch");
    if (!resident.has_execution() || resident.execution().goal() != "civilian_outing" ||
        !resident.execution().routine_enabled() || resident.execution().status() != "needs_plan" ||
        resident.execution().routine_phase() != 0 ||
        resident.execution().routine_steps_size() < 1 ||
        resident.execution().routine_steps_size() > 6)
        return fail("future_plan_not_next_outing");
    return true;
}
bool process(Session &s, const pb::Envelope &input, const std::string &world, Pool &pool,
             unsigned workers, const pb::ObservationBatch &index, const std::string &hash) {
    if (input.protocol_version() != 1 || input.world() != world || input.server_epoch().empty() ||
        input.server_epoch().size() > 128)
        return false;
    if (!s.greeted) {
        if (!input.has_hello() || input.hello().max_frame_bytes() < 1024 ||
            input.hello().max_frame_bytes() > kMaxFrame)
            return false;
        s.epoch = input.server_epoch();
        s.last_request = input.request_id();
        s.greeted = true;
        for (const auto &cap : input.hello().capabilities()) {
            if (cap == "independent_plans_v1")
                s.independent = true;
            if (cap == "pedestrian_navigation_v1")
                s.navigation = true;
            if (cap == "future_plans_v1")
                s.future_plans = true;
        }
        auto out = response(world, s, input.request_id());
        out.mutable_hello()->set_build("akr-npc-service/0.2.0 cpp20 lua5.4.9 protobuf7.36.1");
        out.mutable_hello()->set_mod_version("0.2.0");
        out.mutable_hello()->set_registry_hash(hash);
        out.mutable_hello()->set_max_frame_bytes(kMaxFrame);
        out.mutable_hello()->set_max_residents(kMaxResidents);
        out.mutable_hello()->add_capabilities("independent_plans_v1");
        out.mutable_hello()->add_capabilities("cancel_v1");
        if (pool.speculative_limit()) {
            out.mutable_hello()->add_capabilities("future_plans_v1");
            out.mutable_hello()->set_max_speculative_jobs(pool.speculative_limit());
        }
        if (pool.map()) {
            out.mutable_hello()->add_capabilities("pedestrian_navigation_v1");
            out.mutable_hello()->set_pedestrian_map_id(pool.map()->identity());
        }
        return enqueue(s, out);
    }
    if (input.server_epoch() != s.epoch || input.request_id() <= s.last_request ||
        input.has_hello())
        return false;
    s.last_request = input.request_id();
    if (input.has_status())
        return status(s, world, input.request_id(), "ready", "planner_connected", pool, workers);
    if (input.has_receipt()) {
        // Receipts are acknowledged for bridge delivery/reconciliation. They
        // cannot mutate authoritative state here; the next observation wins.
        const auto &receipt = input.receipt();
        if (receipt.resident_id().empty() || receipt.resident_id().size() > 128 ||
            receipt.action_id().size() > 256 || receipt.state().size() > 32 ||
            receipt.reason().size() > 512)
            return false;
        return status(s, world, input.request_id(), "ready", "receipt_observed", pool, workers);
    }
    if (input.has_cancel()) {
        pool.cancel(input.cancel().request_id());
        return status(s, world, input.request_id(), "ready", "cancel_observed", pool, workers);
    }
    if (input.has_future_plan_request()) {
        if (!s.future_plans || pool.speculative_limit() == 0)
            return status(s, world, input.request_id(), "rejected", "future_plans_unavailable",
                          pool, workers);
        if (s.pending.size() >= 128)
            return status(s, world, input.request_id(), "busy", "pending_limit", pool, workers);
        const auto &request = input.future_plan_request();
        std::string reason;
        if (!validate(request.candidate(), reason) || !valid_future_plan(request, reason))
            return status(s, world, input.request_id(), "rejected", reason, pool, workers);
        auto batch = std::make_shared<pb::ObservationBatch>(request.candidate());
        if (batch->road_nodes().empty()) {
            if (!batch->navigation_id().empty() && batch->navigation_id() != index.navigation_id())
                return status(s, world, input.request_id(), "rejected",
                              "navigation_identity_mismatch", pool, workers);
            *batch->mutable_road_nodes() = index.road_nodes();
            *batch->mutable_road_edges() = index.road_edges();
            batch->set_navigation_id(index.navigation_id());
        }
        if (batch->places().empty())
            *batch->mutable_places() = index.places();
        Pending pending;
        pending.request = input.request_id();
        pending.future_plan = true;
        pending.future_guard = request.guard();
        pending.start = Clock::now();
        auto graph = pool.roads(*batch);
        pending.futures.push_back(pool.future_plan(batch, graph, input.request_id(), request));
        s.pending.push_back(std::move(pending));
        return true;
    }
    if (input.has_navigation()) {
        if (!s.navigation || !pool.map())
            return status(s, world, input.request_id(), "rejected", "navigation_unavailable", pool,
                          workers);
        if (s.pending.size() >= 128)
            return status(s, world, input.request_id(), "busy", "pending_limit", pool, workers);
        Pending p;
        p.request = input.request_id();
        p.navigation = true;
        p.start = Clock::now();
        p.futures.push_back(pool.navigate(input.navigation(), input.request_id()));
        s.pending.push_back(std::move(p));
        return true;
    }
    if (!input.has_observations())
        return false;
    std::string reason;
    if (!validate(input.observations(), reason))
        return status(s, world, input.request_id(), "rejected", reason, pool, workers);
    if (input.observations().revision() <= s.last_revision)
        return status(s, world, input.request_id(), "stale", "observation_revision", pool, workers);
    size_t pendingResults = 0;
    for (const auto &p : s.pending)
        pendingResults += p.futures.size();
    if (pendingResults + input.observations().residents_size() > 128)
        return status(s, world, input.request_id(), "busy", "completion_limit", pool, workers);
    if (s.pending.size() >= (s.independent ? 128 : 4))
        return status(s, world, input.request_id(), "busy", "pending_batch_limit", pool, workers);
    s.last_revision = input.observations().revision();
    auto batch = std::make_shared<pb::ObservationBatch>(input.observations());
    if (batch->road_nodes().empty()) {
        if (!batch->navigation_id().empty() && batch->navigation_id() != index.navigation_id())
            return status(s, world, input.request_id(), "rejected", "navigation_identity_mismatch",
                          pool, workers);
        *batch->mutable_road_nodes() = index.road_nodes();
        *batch->mutable_road_edges() = index.road_edges();
        batch->set_navigation_id(index.navigation_id());
    }
    if (batch->places().empty())
        *batch->mutable_places() = index.places();
    Pending pending;
    pending.request = input.request_id();
    pending.revision = batch->revision();
    pending.start = Clock::now();
    auto graph = pool.roads(*batch);
    for (int i = 0; i < batch->residents_size(); ++i) {
        const auto &resident = batch->residents(i);
        if (resident.has_execution() && !resident.execution().status().empty() &&
            resident.execution().status() != "needs_plan")
            continue;
        pending.futures.push_back(pool.submit(batch, i, graph, input.request_id()));
    }
    s.pending.push_back(std::move(pending));
    return true;
}
bool collect(Session &s, const std::string &world, const std::string &hash, Pool &pool) {
    for (auto pending = s.pending.begin(); pending != s.pending.end();) {
        if (s.output.size() >= 120)
            return true; // Leave room for control acknowledgements.
        bool all = std::all_of(pending->futures.begin(), pending->futures.end(), [](auto &f) {
            return f.wait_for(std::chrono::seconds(0)) == std::future_status::ready;
        });
        if (!s.independent && !all) {
            ++pending;
            continue;
        }
        auto out = response(world, s, pending->request);
        if (!pending->navigation && !pending->future_plan) {
            out.mutable_plans()->set_observation_revision(pending->revision);
            out.mutable_plans()->set_rules_hash(hash);
            out.mutable_plans()->set_compute_ms(
                std::chrono::duration<double, std::milli>(Clock::now() - pending->start).count());
        }
        bool emitted = pending->futures.empty();
        for (auto f = pending->futures.begin(); f != pending->futures.end();) {
            if (f->wait_for(std::chrono::seconds(0)) != std::future_status::ready) {
                ++f;
                continue;
            }
            auto result = f->get();
            emitted = true;
            if (pending->navigation)
                *out.mutable_navigation_result() = std::move(result.navigation);
            else if (pending->future_plan) {
                auto *future = out.mutable_future_plan_result();
                *future->mutable_guard() = pending->future_guard;
                if (result.deferred)
                    future->set_reason(result.reason.empty() ? "worker_deferred" : result.reason);
                else
                    *future->mutable_plan() = std::move(result.plan);
            } else if (result.deferred)
                out.mutable_plans()->set_deferred(out.plans().deferred() + 1);
            else
                *out.mutable_plans()->add_plans() = std::move(result.plan);
            f = pending->futures.erase(f);
        }
        if (!pending->navigation && !pending->future_plan)
            out.mutable_plans()->set_complete(pending->futures.empty());
        if (!emitted && pending->navigation &&
            Clock::now() - pending->last_progress >= std::chrono::milliseconds(250)) {
            auto progress = pool.progress(pending->request);
            if (progress.state() == "SOLVING" || progress.state() == "WAITING_MAP") {
                *out.mutable_navigation_result() = std::move(progress);
                emitted = true;
            }
            pending->last_progress = Clock::now();
        }
        if (emitted && !enqueue(s, out))
            return false;
        if (pending->futures.empty())
            pending = s.pending.erase(pending);
        else
            ++pending;
    }
    return true;
}
} // namespace

int serve(const std::filesystem::path &path, const std::string &world,
          const std::filesystem::path &rules, unsigned workers,
          const std::filesystem::path &map_index, const std::filesystem::path &pedestrian_map,
          size_t map_cache_mb, unsigned map_io_threads, unsigned speculative_jobs) {
    if (workers < 1 || workers > 8 || speculative_jobs > 2 || speculative_jobs > workers - 1)
        throw std::runtime_error("speculative jobs must be 0..2 and at most workers-1");
    pb::ObservationBatch index;
    if (!map_index.empty()) {
        if (!std::filesystem::exists(map_index) ||
            std::filesystem::file_size(map_index) > 4 * 1024 * 1024)
            throw std::runtime_error("invalid/missing map index");
        std::ifstream file(map_index, std::ios::binary);
        std::string bytes(std::istreambuf_iterator<char>(file), {}), reason;
        if (!index.ParseFromString(bytes) || !validate(index, reason) || !index.residents().empty())
            throw std::runtime_error("invalid map index: " + reason);
    }
    const std::string hash = rules_hash(rules);
    std::unique_ptr<MapStore> pedestrian;
    if (!pedestrian_map.empty())
        pedestrian =
            std::make_unique<MapStore>(pedestrian_map, MapOptions{map_cache_mb * 1024 * 1024,
                                                                  8 * 1024 * 1024, map_io_threads});
    Pool pool(workers, speculative_jobs, rules, pedestrian.get());
    const std::string socket_path = path.string();
    if (socket_path.size() >= sizeof(sockaddr_un::sun_path))
        throw std::runtime_error("Unix socket path too long");
    std::filesystem::create_directories(path.parent_path());
    struct stat st{};
    if (lstat(socket_path.c_str(), &st) == 0) {
        if (!S_ISSOCK(st.st_mode) || st.st_uid != geteuid())
            throw std::runtime_error("refusing to remove non-owned socket path");
        const int probe = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
        sockaddr_un address{};
        address.sun_family = AF_UNIX;
        std::strcpy(address.sun_path, socket_path.c_str());
        const int connected =
            connect(probe, reinterpret_cast<sockaddr *>(&address), sizeof(address));
        const int saved = errno;
        close(probe);
        if (connected == 0 || saved != ECONNREFUSED)
            throw std::runtime_error("socket is active or inaccessible");
        if (unlink(socket_path.c_str()) != 0)
            throw std::runtime_error("cannot remove stale socket");
    }
    const int listener = socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (listener < 0)
        throw std::runtime_error("cannot create Unix socket");
    sockaddr_un address{};
    address.sun_family = AF_UNIX;
    std::strcpy(address.sun_path, socket_path.c_str());
    if (bind(listener, reinterpret_cast<sockaddr *>(&address), sizeof(address)) != 0 ||
        chmod(socket_path.c_str(), 0660) != 0 || listen(listener, 2) != 0) {
        close(listener);
        throw std::runtime_error(std::string("cannot bind socket: ") + std::strerror(errno));
    }
    struct SocketCleanup {
        int fd;
        std::string path;
        ~SocketCleanup() {
            close(fd);
            unlink(path.c_str());
        }
    } cleanup{listener, socket_path};
    struct sigaction action{};
    action.sa_handler = stop_signal;
    sigemptyset(&action.sa_mask);
    sigaction(SIGTERM, &action, nullptr);
    sigaction(SIGINT, &action, nullptr);
    signal(SIGPIPE, SIG_IGN);
    std::unique_ptr<Session> session;
    std::cout << "npc-service ready world=" << world << " workers=" << workers << " rules=" << hash
              << " road_nodes=" << index.road_nodes_size() << '\n'
              << std::flush;
    while (!stopping) {
        pollfd descriptors[2]{
            {listener, POLLIN, 0},
            {session ? session->fd : -1,
             static_cast<short>(POLLIN | (session && !session->output.empty() ? POLLOUT : 0)), 0}};
        const int ready = poll(descriptors, 2, 10);
        if (ready < 0) {
            if (errno == EINTR)
                continue;
            throw std::runtime_error("poll failed");
        }
        if (descriptors[0].revents & POLLIN) {
            const int fd = accept4(listener, nullptr, nullptr, SOCK_NONBLOCK | SOCK_CLOEXEC);
            if (fd >= 0) {
                // This is a private single-game socket, not a public server.
                if (session)
                    close(fd);
                else {
                    pool.cancel_all();
                    session = std::make_unique<Session>();
                    session->fd = fd;
                }
            }
        }
        if (!session)
            continue;
        bool alive = !(descriptors[1].revents & (POLLERR | POLLNVAL));
        if (descriptors[1].revents & (POLLIN | POLLHUP)) {
            char buffer[8192];
            while (alive) {
                const ssize_t count = recv(session->fd, buffer, sizeof(buffer), 0);
                if (count == 0) {
                    alive = false;
                    break;
                }
                if (count < 0) {
                    if (errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR)
                        alive = false;
                    break;
                }
                if (session->input.empty())
                    session->partial_started = Clock::now();
                session->input.append(buffer, count);
                if (session->input.size() > kMaxFrame + 4 + sizeof(buffer)) {
                    alive = false;
                    break;
                }
                while (session->input.size() >= 4) {
                    uint32_t encoded;
                    std::memcpy(&encoded, session->input.data(), 4);
                    const size_t size = ntohl(encoded);
                    if (size == 0 || size > kMaxFrame) {
                        alive = false;
                        break;
                    }
                    if (session->input.size() < size + 4)
                        break;
                    pb::Envelope input;
                    if (!input.ParseFromArray(session->input.data() + 4, size) ||
                        !process(*session, input, world, pool, workers, index, hash)) {
                        alive = false;
                        break;
                    }
                    session->input.erase(0, size + 4);
                    session->partial_started = Clock::now();
                }
            }
        }
        if (alive)
            alive = collect(*session, world, hash, pool);
        if (alive && !session->output.empty()) {
            auto &output = session->output.front();
            const ssize_t written = send(session->fd, output.data() + session->output_offset,
                                         output.size() - session->output_offset, MSG_NOSIGNAL);
            if (written > 0) {
                session->output_offset += written;
                if (session->output_offset == output.size()) {
                    session->output.pop_front();
                    session->output_offset = 0;
                }
            } else if (written < 0 && errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR)
                alive = false;
        }
        const auto now = Clock::now();
        if ((!session->greeted && now - session->connected > std::chrono::seconds(5)) ||
            (!session->input.empty() && now - session->partial_started > std::chrono::seconds(2)))
            alive = false;
        if (!alive) {
            pool.cancel_all();
            session.reset();
            // Cancellation acknowledgments only report that the flag was observed. Do not
            // accept a reconnect until every speculative native search has reached terminal.
            if (!pool.wait_speculative_idle(std::chrono::seconds(5))) {
                std::cerr << "npc-service speculative jobs did not drain after disconnect\n";
                return 2;
            }
        }
    }
    pool.cancel_all();
    return 0;
}
} // namespace npc
