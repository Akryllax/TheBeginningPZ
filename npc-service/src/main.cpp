#include "planner.hpp"
#include <algorithm>
#include <iostream>

int main(int argc, char **argv) {
    std::filesystem::path socket, rules, map, pedestrian;
    std::string world;
    unsigned workers = 4, io_threads = 1, speculative_jobs = 1;
    size_t cache_mb = 64;
    bool speculative_jobs_set = false;
    try {
        for (int i = 1; i < argc; ++i) {
            std::string arg = argv[i];
            if (arg == "--help") {
                std::cout << "akr-npc-service --socket PATH --world NAME --rules DIR [--workers 4] "
                             "[--map-index PATH] [--pedestrian-map PATH] [--map-cache-mb 64] "
                             "[--map-io-threads 1] [--speculative-jobs 1]\n";
                return 0;
            }
            if (i + 1 == argc)
                throw std::runtime_error("missing argument: " + arg);
            if (arg == "--socket")
                socket = argv[++i];
            else if (arg == "--world")
                world = argv[++i];
            else if (arg == "--rules")
                rules = argv[++i];
            else if (arg == "--map-index")
                map = argv[++i];
            else if (arg == "--pedestrian-map")
                pedestrian = argv[++i];
            else if (arg == "--map-cache-mb")
                cache_mb = std::stoul(argv[++i]);
            else if (arg == "--map-io-threads")
                io_threads = std::stoul(argv[++i]);
            else if (arg == "--workers")
                workers = std::stoul(argv[++i]);
            else if (arg == "--speculative-jobs") {
                speculative_jobs = std::stoul(argv[++i]);
                speculative_jobs_set = true;
            } else
                throw std::runtime_error("unknown argument: " + arg);
        }
        if (socket.empty() || world.empty() || rules.empty() || workers < 1 || workers > 8 ||
            cache_mb < 1 || cache_mb > 512 || io_threads < 1 || io_threads > 2)
            throw std::runtime_error("required --socket, --world, --rules; workers 1..8, cache "
                                     "1..512 MiB, I/O threads 1..2");
        if (!speculative_jobs_set)
            speculative_jobs = std::min(1u, workers - 1);
        if (speculative_jobs > 2 || speculative_jobs > workers - 1)
            throw std::runtime_error("speculative jobs must be 0..2 and at most workers-1");
        return npc::serve(socket, world, rules, workers, map, pedestrian, cache_mb, io_threads,
                          speculative_jobs);
    } catch (const std::exception &error) {
        std::cerr << "npc-service: " << error.what() << '\n';
        return 1;
    }
}
