#pragma once
#include <condition_variable>
#include <exception>
#include <mutex>
#include <thread>
#include <vector>

// One producer, one writer, two bounded buffers. A single consumer preserves
// submission order even when the producer runs ahead of storage.
template<class Item, class Sink> class OrderedBatch {
  Sink sink;
  std::vector<Item> staging, pending;
  std::mutex mutex;
  std::condition_variable changed;
  bool busy=false, done=false;
  std::exception_ptr failure;
  std::thread writer;
  static constexpr size_t capacity=16384;

  void run() {
    std::unique_lock<std::mutex> lock(mutex);
    for (;;) {
      changed.wait(lock,[&]{return busy || done;});
      if (done) return;
      lock.unlock();
      try {
        for (const auto &item:pending) sink(item);
      } catch (...) {
        lock.lock();
        failure=std::current_exception();
        changed.notify_one();
        return;
      }
      lock.lock();
      busy=false;
      changed.notify_one();
    }
  }

  void submit() {
    std::unique_lock<std::mutex> lock(mutex);
    changed.wait(lock,[&]{return !busy || failure;});
    if (failure) std::rethrow_exception(failure);
    pending.clear();
    staging.swap(pending);
    busy=true;
    changed.notify_one();
  }

  void stop() {
    if (!writer.joinable()) return;
    {
      std::lock_guard<std::mutex> lock(mutex);
      done=true;
    }
    changed.notify_one();
    writer.join();
  }

 public:
  OrderedBatch(bool parallel, Sink output):sink(output) {
    if (!parallel) return;
    staging.reserve(capacity);
    pending.reserve(capacity);
    try {
      writer=std::thread([this]{run();});
    } catch (const std::system_error &) {
      // A constrained process can still use the serial path.
    }
  }
  ~OrderedBatch(){stop();}
  void push(const Item &item) {
    if (!writer.joinable()) return sink(item);
    staging.push_back(item);
    if (staging.size()==capacity) submit();
  }
  void finish() {
    if (!writer.joinable()) return;
    if (!staging.empty()) submit();
    std::unique_lock<std::mutex> lock(mutex);
    changed.wait(lock,[&]{return !busy || failure;});
    if (failure) std::rethrow_exception(failure);
    lock.unlock();
    stop();
  }
};
