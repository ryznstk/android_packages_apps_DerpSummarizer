/*
 * SPDX-FileCopyrightText: oddlyspaced
 * SPDX-License-Identifier: Apache-2.0
 */

#include "summarizer_core.h"

#include <mutex>
#include <vector>

#include "llama.h"

namespace evolution {

namespace {

constexpr int kContextSize = 2048;

void quiet_log(ggml_log_level level, const char* text, void* /* user_data */) {
    (void)level;
    (void)text;
}

void init_backend_once() {
    static std::once_flag once;
    std::call_once(once, [] {
        llama_log_set(quiet_log, nullptr);
        llama_backend_init();
    });
}

}  // namespace

Summarizer::~Summarizer() {
    if (ctx_) llama_free(ctx_);
    if (model_) llama_model_free(model_);
}

bool Summarizer::load(const std::string& path, int threads, std::string* error) {
    init_backend_once();
    threads_ = threads > 0 ? threads : 4;

    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0;
    model_ = llama_model_load_from_file(path.c_str(), mparams);
    if (!model_) {
        if (error) *error = "failed to load model";
        return false;
    }

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = kContextSize;
    cparams.n_batch = 512;
    cparams.n_threads = threads_;
    cparams.n_threads_batch = threads_;
    ctx_ = llama_init_from_model(model_, cparams);
    if (!ctx_) {
        if (error) *error = "failed to create context";
        llama_model_free(model_);
        model_ = nullptr;
        return false;
    }
    return true;
}

std::string Summarizer::apply_template(const std::string& system, const std::string& user) {
    const char* tmpl = llama_model_chat_template(model_, nullptr);
    std::vector<llama_chat_message> chat;
    if (!system.empty()) chat.push_back({"system", system.c_str()});
    chat.push_back({"user", user.c_str()});

    std::vector<char> buf((system.size() + user.size()) * 2 + 512);
    int32_t n = llama_chat_apply_template(tmpl, chat.data(), chat.size(), true, buf.data(),
                                          static_cast<int32_t>(buf.size()));
    if (n > static_cast<int32_t>(buf.size())) {
        buf.resize(n);
        n = llama_chat_apply_template(tmpl, chat.data(), chat.size(), true, buf.data(),
                                      static_cast<int32_t>(buf.size()));
    }
    if (n < 0) {
        // No usable template in the model; fall back to plain text.
        return system + "\n\n" + user + "\n";
    }
    return std::string(buf.data(), n);
}

std::string Summarizer::generate(const std::string& system, const std::string& user,
                                 int max_tokens, std::string* error) {
    if (!model_ || !ctx_) {
        if (error) *error = "model not loaded";
        return {};
    }

    const llama_vocab* vocab = llama_model_get_vocab(model_);
    const std::string prompt = apply_template(system, user);

    int32_t n_prompt = -llama_tokenize(vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
                                       nullptr, 0, true, true);
    if (n_prompt <= 0) {
        if (error) *error = "tokenization failed";
        return {};
    }
    std::vector<llama_token> tokens(n_prompt);
    if (llama_tokenize(vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()), tokens.data(),
                       n_prompt, true, true) < 0) {
        if (error) *error = "tokenization failed";
        return {};
    }

    const int n_ctx = static_cast<int>(llama_n_ctx(ctx_));
    if (n_prompt + max_tokens >= n_ctx) {
        // Keep the head (instructions) and the most recent tail of the prompt.
        if (error) *error = "prompt too long";
        return {};
    }

    llama_memory_clear(llama_get_memory(ctx_), true);

    llama_sampler* smpl = llama_sampler_chain_init(llama_sampler_chain_default_params());
    llama_sampler_chain_add(smpl, llama_sampler_init_greedy());

    std::string out;
    llama_batch batch = llama_batch_get_one(tokens.data(), n_prompt);
    llama_token tok;
    for (int i = 0; i < max_tokens; i++) {
        if (llama_decode(ctx_, batch) != 0) {
            if (error) *error = "decode failed";
            out.clear();
            break;
        }
        tok = llama_sampler_sample(smpl, ctx_, -1);
        if (llama_vocab_is_eog(vocab, tok)) break;

        char piece[256];
        int32_t n = llama_token_to_piece(vocab, tok, piece, sizeof(piece), 0, false);
        if (n > 0) out.append(piece, n);
        batch = llama_batch_get_one(&tok, 1);
    }
    llama_sampler_free(smpl);
    return out;
}

}  // namespace evolution
