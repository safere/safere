// Copyright (c) 2026 Eddie Aftandilian.
// Licensed under the BSD 3-Clause License (see LICENSE file).

#pragma once

#include <hs.h>

#include <algorithm>
#include <limits>
#include <memory>
#include <stdexcept>
#include <string>
#include <string_view>
#include <vector>

// A block database can be compiled independently of the scratch space needed
// for scanning. Keep scratch allocation out of compile-only measurements.
class HyperscanRegex {
 public:
  using Scratch = std::unique_ptr<hs_scratch_t, decltype(&hs_free_scratch)>;

  static HyperscanRegex compile(const std::string& pattern) {
    hs_database_t* database = nullptr;
    hs_compile_error_t* error = nullptr;
    hs_error_t result = hs_compile(expression(pattern), kFlags, HS_MODE_BLOCK,
                                   nullptr, &database, &error);
    return checked(result, database, error);
  }

  static HyperscanRegex compile_set(const std::vector<std::string>& patterns) {
    if (patterns.size() > std::numeric_limits<unsigned>::max()) {
      throw std::length_error("too many Hyperscan expressions");
    }
    std::vector<const char*> expressions;
    std::vector<unsigned> ids;
    std::vector<unsigned> flags(patterns.size(), kFlags | HS_FLAG_SINGLEMATCH);
    for (const auto& pattern : patterns) {
      ids.push_back(ids.size());
      expressions.push_back(expression(pattern));
    }
    hs_database_t* database = nullptr;
    hs_compile_error_t* error = nullptr;
    hs_error_t result = hs_compile_multi(
        expressions.data(), flags.data(), ids.data(), ids.size(), HS_MODE_BLOCK,
        nullptr, &database, &error);
    return checked(result, database, error, patterns.size());
  }

  size_t database_bytes() const {
    size_t bytes;
    if (hs_database_size(database_.get(), &bytes) != HS_SUCCESS) {
      throw std::runtime_error("Hyperscan database size unavailable");
    }
    return bytes;
  }

  static size_t scratch_bytes(const Scratch& scratch) {
    size_t bytes;
    if (hs_scratch_size(scratch.get(), &bytes) != HS_SUCCESS) {
      throw std::runtime_error("Hyperscan scratch size unavailable");
    }
    return bytes;
  }

  Scratch make_scratch() const {
    hs_scratch_t* scratch = nullptr;
    if (hs_alloc_scratch(database_.get(), &scratch) != HS_SUCCESS) {
      throw std::runtime_error("Hyperscan scratch allocation failed");
    }
    return Scratch(scratch, hs_free_scratch);
  }

  bool find(std::string_view text, const Scratch& scratch) const {
    auto stop = [](unsigned, unsigned long long, unsigned long long, unsigned,
                   void*) { return 1; };
    return scan(text, scratch, stop, nullptr) == HS_SCAN_TERMINATED;
  }

  void matching_ids(std::string_view text, const Scratch& scratch,
                    std::vector<unsigned>& ids) const {
    ids.clear();
    // SINGLEMATCH bounds the number of callbacks. Reserve before entering C
    // so that recording a match cannot throw across the callback boundary.
    ids.reserve(count_);
    auto collect = [](unsigned id, unsigned long long, unsigned long long,
                      unsigned, void* context) {
      static_cast<std::vector<unsigned>*>(context)->push_back(id);
      return 0;
    };
    scan(text, scratch, collect, &ids);
    std::sort(ids.begin(), ids.end());
  }

 private:
  static constexpr unsigned kFlags = HS_FLAG_UTF8 | HS_FLAG_ALLOWEMPTY;

  static const char* expression(const std::string& pattern) {
    if (pattern.find('\0') != std::string::npos) {
      throw std::invalid_argument("Hyperscan patterns cannot contain NUL");
    }
    return pattern.c_str();
  }

  HyperscanRegex(hs_database_t* database, unsigned count)
      : database_(database, hs_free_database), count_(count) {}

  static HyperscanRegex checked(hs_error_t result, hs_database_t* database,
                                hs_compile_error_t* error, unsigned count = 1) {
    if (result != HS_SUCCESS) {
      std::string message = error ? error->message : "Hyperscan compile failed";
      hs_free_compile_error(error);
      throw std::runtime_error(message);
    }
    return HyperscanRegex(database, count);
  }

  hs_error_t scan(std::string_view text, const Scratch& scratch,
                  match_event_handler callback, void* context) const {
    if (text.size() > std::numeric_limits<unsigned>::max()) {
      throw std::length_error("Hyperscan block exceeds unsigned length");
    }
    // hs_scan requires a non-null pointer even for a zero-length block.
    const char* data = text.empty() ? "" : text.data();
    hs_error_t result = hs_scan(database_.get(), data, text.size(), 0,
                                scratch.get(), callback, context);
    if (result == HS_SCAN_TERMINATED || result == HS_SUCCESS) return result;
    throw std::runtime_error("Hyperscan scan failed: " + std::to_string(result));
  }

  std::unique_ptr<hs_database_t, decltype(&hs_free_database)> database_;
  unsigned count_;
};
