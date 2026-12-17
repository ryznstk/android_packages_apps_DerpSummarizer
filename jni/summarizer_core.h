/*
 * SPDX-FileCopyrightText: oddlyspaced
 * SPDX-License-Identifier: Apache-2.0
 */

#pragma once

#include <string>

struct llama_model;
struct llama_context;

namespace evolution {

// Owns a loaded GGUF model and runs short, greedy generations on it.
class Summarizer {
  public:
    ~Summarizer();

    // Loads the model at |path|. Returns false and fills |error| on failure.
    bool load(const std::string& path, int threads, std::string* error);

    // Formats |system| + |user| with the model's chat template and generates
    // at most |max_tokens| tokens. Returns an empty string on failure.
    std::string generate(const std::string& system, const std::string& user, int max_tokens,
                         std::string* error);

    bool loaded() const { return model_ != nullptr; }

  private:
    std::string apply_template(const std::string& system, const std::string& user);

    llama_model* model_ = nullptr;
    llama_context* ctx_ = nullptr;
    int threads_ = 4;
};

}  // namespace evolution
