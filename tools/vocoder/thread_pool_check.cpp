// SPDX-License-Identifier: GPL-3.0-or-later
#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cstdlib>
#include <future>
#include <iostream>
#include "thread_pool.hpp"

using namespace std::chrono_literals;

static void check(bool ok, const char* what) {
  if (!ok) { std::cerr << what << '\n'; std::exit(1); }
}

static void rapid_dispatch(int threads) {
  constexpr std::array<int, 8> sizes{-1, 0, 1, 2, 3, 8, 31, 64};
  mmvoc::ThreadPool pool(threads);
  std::array<std::atomic<int>, 64> actual{};
  for (auto& count : actual) std::atomic_init(&count, 0);
  std::array<int, 64> expected{};
  for (int round = 0; round < 4096; ++round) {
    const int n = sizes[round % sizes.size()];
    pool.parallel_for(n, [&actual, n, round](int i) {
      check(i >= 0 && i < n, "unexpected tile");
      if ((i + round) % 17 == 0) std::this_thread::yield();
      actual[i].fetch_add(1, std::memory_order_relaxed);
    });
    for (int i = 0; i < static_cast<int>(actual.size()); ++i) {
      if (i < n) ++expected[i];
      check(actual[i].load(std::memory_order_relaxed) == expected[i], "missing or duplicate tile");
    }
  }
}

static void wait_for_participant() {
  mmvoc::ThreadPool pool(4);
  std::promise<void> entered, resume;
  auto entered_worker = entered.get_future().share();
  auto release_worker = resume.get_future().share();
  std::atomic<bool> reserved{false};
  auto caller = std::async(std::launch::async, [&] {
    const auto owner = std::this_thread::get_id();
    std::atomic<int> finished{0};
    pool.parallel_for(64, [&](int) {
      if (std::this_thread::get_id() == owner) entered_worker.wait();
      else if (!reserved.exchange(true)) {
        entered.set_value();
        release_worker.wait();
      }
      ++finished;
    });
    return finished.load();
  });
  check(entered_worker.wait_for(5s) == std::future_status::ready, "no helper entered");
  check(caller.wait_for(20ms) == std::future_status::timeout, "returned while a helper owned a tile");
  resume.set_value();
  check(caller.wait_for(5s) == std::future_status::ready && caller.get() == 64, "failed to join");
}

int main() {
  for (int threads : {1, 2, 5, 8}) rapid_dispatch(threads);
  wait_for_participant();
  std::cout << "Passed 16384 dispatches and a delayed participating worker\n";
}
