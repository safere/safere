// Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

// Only the separate RE2 memory executable links these replacements. Count live
// C++ allocation requests, excluding allocator metadata and rounding.
#include <atomic>
#include <cstddef>
#include <cstdlib>
#include <limits>
#include <memory>
#include <new>
#include <stdexcept>
#include <string>

#include "re2/re2.h"

namespace {
std::atomic<std::ptrdiff_t> live_bytes{0};

struct Header {
  void* base;
  size_t size;
};

void* allocate(size_t size, size_t alignment) {
  const size_t payload = size == 0 ? 1 : size;
  if (payload > std::numeric_limits<size_t>::max() - sizeof(Header) - alignment) {
    throw std::bad_alloc();
  }
  size_t space = payload + alignment;
  auto base = static_cast<char*>(std::malloc(space + sizeof(Header)));
  if (!base) throw std::bad_alloc();
  void* data = base + sizeof(Header);
  std::align(alignment, payload, data, space);
  new (static_cast<char*>(data) - sizeof(Header)) Header{base, size};
  live_bytes.fetch_add(size, std::memory_order_relaxed);
  return data;
}

void release(void* ptr) noexcept {
  if (!ptr) return;
  auto header = reinterpret_cast<Header*>(static_cast<char*>(ptr) - sizeof(Header));
  live_bytes.fetch_sub(header->size, std::memory_order_relaxed);
  std::free(header->base);
}
}  // namespace

void* operator new(size_t size) { return allocate(size, __STDCPP_DEFAULT_NEW_ALIGNMENT__); }
void* operator new[](size_t size) { return ::operator new(size); }
void* operator new(size_t size, std::align_val_t alignment) {
  return allocate(size, static_cast<size_t>(alignment));
}
void* operator new[](size_t size, std::align_val_t alignment) {
  return ::operator new(size, alignment);
}
void operator delete(void* ptr) noexcept { release(ptr); }
void operator delete[](void* ptr) noexcept { release(ptr); }
void operator delete(void* ptr, size_t) noexcept { release(ptr); }
void operator delete[](void* ptr, size_t) noexcept { release(ptr); }
void operator delete(void* ptr, std::align_val_t) noexcept { release(ptr); }
void operator delete[](void* ptr, std::align_val_t) noexcept { release(ptr); }
void operator delete(void* ptr, size_t, std::align_val_t) noexcept { release(ptr); }
void operator delete[](void* ptr, size_t, std::align_val_t) noexcept { release(ptr); }

long re2_retained_bytes(const std::string& pattern, const std::string& input, int searches) {
  auto sample = [&] {
    auto before = live_bytes.load();
    auto regex = std::make_unique<RE2>(pattern);
    if (!regex->ok()) throw std::runtime_error(regex->error());
    if (searches > 0) before = live_bytes.load();
    for (int i = 0; i < searches; ++i) {
      regex->Match(input, 0, input.size(), RE2::UNANCHORED, nullptr, 0);
    }
    return live_bytes.load() - before;
  };
  sample();  // Initialize shared tables before measuring a fresh instance.
  return sample();
}
