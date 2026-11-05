// Standalone NDK test, outside the app library. Link static libc++ and
// -Wl,--wrap=pthread_create to inject thread creation failure without production hooks.
#include "parallel.h"

#include <cerrno>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <pthread.h>
#include <stdexcept>
#include <string>
#include <system_error>

namespace {
std::atomic<int> launches{0};
std::atomic<int> failOn{0};
std::atomic<bool> entered{false};
std::atomic<bool> proceed{true};
std::atomic<bool> startTimedOut{false};

void check(bool ok, const char* message) {
    if (!ok) { std::fprintf(stderr, "FAIL: %s\n", message); std::exit(1); }
}

struct Active {
    std::atomic<int>& count;
    explicit Active(std::atomic<int>& value) : count(value) { ++count; }
    ~Active() { --count; }
};
}  // namespace

extern "C" int __real_pthread_create(pthread_t*, const pthread_attr_t*,
                                     void* (*)(void*), void*);
extern "C" int __wrap_pthread_create(pthread_t* thread, const pthread_attr_t* attr,
                                     void* (*run)(void*), void* arg) {
    const int attempt = ++launches;
    if (attempt == failOn.load()) {
        if (attempt > 1) {
            const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
            while (!entered.load()) {
                if (std::chrono::steady_clock::now() > deadline) {
                    startTimedOut = true;
                    break;
                }
                std::this_thread::yield();
            }
        }
        proceed = true;
        return EAGAIN;
    }
    return __real_pthread_create(thread, attr, run, arg);
}

int main() {
    check(std::thread::hardware_concurrency() >= 3, "use an emulator with at least 3 CPU cores");
    int small = 0;
    ct::parallelFor(0, 64, [&](std::size_t, std::size_t) { ++small; });
    ct::parallelFor(7, 64, [&](std::size_t b, std::size_t e) { small += e - b; });
    check(small == 7 && launches == 0, "empty/small ranges must not start threads");
    std::puts("PASS empty and small ranges");

    std::vector<std::atomic<int>> hits(1003);
    for (auto& hit : hits) hit = 0;
    ct::parallelFor(hits.size(), 64, [&](std::size_t b, std::size_t e) {
        for (auto p = b; p < e; ++p) ++hits[p];
    });
    for (auto& hit : hits) check(hit == 1, "each point including the tail must run exactly once");
    std::puts("PASS parallel ranges and tail");

    for (const int fail : {1, 2}) {
        launches = 0; failOn = fail; entered = false; proceed = false; startTimedOut = false;
        std::atomic<int> active{0};
        bool caught = false;
        try {
            ct::parallelFor(129, 1, [&](std::size_t, std::size_t) {
                Active guard(active);
                entered = true;
                while (!proceed.load()) std::this_thread::yield();
            });
        } catch (const std::system_error&) {
            caught = true;
        }
        check(caught && !startTimedOut && launches == fail, "thread launch failure must propagate");
        check(active == 0, "all existing workers must finish before failure propagates");
        std::printf("PASS launch failure at worker %d\n", fail);
    }

    launches = 0; failOn = 0; proceed = true;
    std::atomic<int> active{0};
    bool caught = false;
    try {
        ct::parallelFor(129, 1, [&](std::size_t b, std::size_t) {
            Active guard(active);
            if (b == 0) throw std::runtime_error("worker failure");
        });
    } catch (const std::runtime_error& e) {
        caught = std::string(e.what()) == "worker failure";
    }
    check(caught && active == 0, "worker errors must propagate after every worker is joined");
    std::puts("PASS worker exception cleanup");
}
