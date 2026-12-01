#pragma once
// weight-ctx.h: format-independent weight loading context for ggml backends
//
// Manages a ggml_context for weight tensors + their backend buffer.
// Used by gguf-weights.h for all model loaders.
//
// Usage:
//   WeightCtx wctx;
//   wctx_init(&wctx, n_tensors);
//   ggml_tensor * w = <loader>_load_tensor(&wctx, source, "name");
//   wctx_alloc(&wctx, backend);

#include "ggml-alloc.h"
#include "ggml-backend.h"
#include "ggml-cpu.h"
#include "ggml.h"
#include "qt-error.h"

#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <memory>
#include <unordered_map>
#include <vector>

extern "C" ggml_backend_buffer_t ggml_backend_multi_buffer_alloc_buffer(ggml_backend_buffer_t * buffers, size_t n_buffers);

struct WeightCtx {
    struct ggml_context * ctx;
    ggml_backend_buffer_t buffer;

    struct PendingCopy {
        struct ggml_tensor * tensor;
        const void *         src;
        size_t               nbytes;
        size_t               offset;  // byte offset into dst tensor (0 for regular loads)
    };

    std::vector<PendingCopy> pending;

    // Staging buffers for type-converted data, kept alive until wctx_alloc.
    // unique_ptr keeps the data address stable even when the outer vector grows,
    // so src pointers stored in pending stay valid across staging.push_back().
    std::vector<std::unique_ptr<float[]>> staging;
};

static void wctx_init(WeightCtx * wctx, int n_tensors) {
    size_t                  ctx_size = (size_t) n_tensors * ggml_tensor_overhead() + 1024;
    struct ggml_init_params params   = {
        /*.mem_size   =*/ctx_size,
        /*.mem_buffer =*/NULL,
        /*.no_alloc   =*/true,
    };
    wctx->ctx    = ggml_init(params);
    wctx->buffer = NULL;
    wctx->pending.clear();
    wctx->pending.reserve(n_tensors);
}

static ggml_backend_buffer_type_t wctx_find_cpu_repack_buft(ggml_backend_t backend) {
    if (!backend) return NULL;
    const char * bname = ggml_backend_name(backend);
    if (!bname || strcmp(bname, "CPU") != 0) return NULL;
    // Runtime verify ARM64 NEON + (i8mm or dotprod) so repack tensor->extra is always valid
    if (!ggml_cpu_has_neon() || (!ggml_cpu_has_matmul_int8() && !ggml_cpu_has_dotprod())) {
        return NULL;
    }
    ggml_backend_dev_t dev = ggml_backend_get_device(backend);
    ggml_backend_reg_t reg = dev ? ggml_backend_dev_backend_reg(dev) : NULL;
    if (!reg) return NULL;
    auto get_extra = (ggml_backend_dev_get_extra_bufts_t)
        ggml_backend_reg_get_proc_address(reg, "ggml_backend_dev_get_extra_bufts");
    if (!get_extra) return NULL;
    ggml_backend_buffer_type_t * extra = get_extra(dev);
    if (!extra) return NULL;
    for (int i = 0; extra[i] != NULL; ++i) {
        const char * name = ggml_backend_buft_name(extra[i]);
        if (name && strcmp(name, "CPU_REPACK") == 0) {
            return extra[i];
        }
    }
    return NULL;
}

static bool wctx_tensor_can_repack(const struct ggml_tensor * t) {
    if (!t || ggml_n_dims(t) != 2) return false;
    const char * name = t->name;
    if (!name || name[0] == '\0') return false;
    if (strstr(name, "embd") || strstr(name, "embed") ||
        strstr(name, "codebook") || strstr(name, "norm")) {
        return false;
    }
    const bool is_linear_proj =
        strstr(name, ".attn_") != NULL ||
        strstr(name, ".ffn_") != NULL ||
        strstr(name, ".codec_head.") != NULL ||
        strstr(name, ".lm_head.") != NULL ||
        strstr(name, ".mtp_proj.") != NULL ||
        strstr(name, ".text_proj.") != NULL ||
        strstr(name, ".input_proj.") != NULL ||
        strstr(name, ".output_proj.") != NULL;
    if (!is_linear_proj) return false;
    const size_t len = strlen(name);
    if (len < 7 || strcmp(name + len - 7, ".weight") != 0) return false;

    switch (t->type) {
        case GGML_TYPE_Q4_K:
        case GGML_TYPE_Q5_K:
        case GGML_TYPE_Q6_K:
            return (t->ne[1] % 8) == 0;
        case GGML_TYPE_Q4_0:
        case GGML_TYPE_Q8_0:
            return (t->ne[1] % 4) == 0;
        default:
            return false;
    }
}

static ggml_backend_buffer_t wctx_alloc_tensor_group(ggml_backend_buffer_type_t            buft,
                                                     const std::vector<struct ggml_tensor *> & tensors) {
    if (tensors.empty()) return NULL;
    const size_t align = ggml_backend_buft_get_alignment(buft);
    size_t       total = align;
    for (struct ggml_tensor * t : tensors) {
        const size_t sz = ggml_backend_buft_get_alloc_size(buft, t);
        total += GGML_PAD(sz, align);
    }
    ggml_backend_buffer_t buf = ggml_backend_buft_alloc_buffer(buft, total);
    if (!buf) return NULL;
    struct ggml_tallocr talloc = ggml_tallocr_new(buf);
    for (struct ggml_tensor * t : tensors) {
        if (ggml_tallocr_alloc(&talloc, t) != GGML_STATUS_SUCCESS) {
            for (struct ggml_tensor * rt : tensors) {
                rt->buffer = NULL;
                rt->data   = NULL;
                rt->extra  = NULL;
            }
            ggml_backend_buffer_free(buf);
            return NULL;
        }
    }
    return buf;
}

static bool wctx_alloc(WeightCtx * wctx, ggml_backend_t backend) {
    ggml_backend_buffer_type_t repack_buft = wctx_find_cpu_repack_buft(backend);

    std::vector<struct ggml_tensor *> repack_tensors;
    std::vector<struct ggml_tensor *> default_tensors;
    if (repack_buft) {
        for (struct ggml_tensor * t = ggml_get_first_tensor(wctx->ctx); t != NULL; t = ggml_get_next_tensor(wctx->ctx, t)) {
            if (wctx_tensor_can_repack(t)) {
                repack_tensors.push_back(t);
            } else {
                default_tensors.push_back(t);
            }
        }
    }

    if (!repack_tensors.empty()) {
        ggml_backend_buffer_type_t default_buft = ggml_backend_get_default_buffer_type(backend);
        ggml_backend_buffer_t      repack_buf   = wctx_alloc_tensor_group(repack_buft, repack_tensors);
        if (!repack_buf) {
            qt_log(QT_LOG_WARN, "[WeightCtx] CPU_REPACK buffer alloc failed, falling back to default CPU buffer");
            wctx->buffer = ggml_backend_alloc_ctx_tensors(wctx->ctx, backend);
            repack_tensors.clear();
        } else {
            ggml_backend_buffer_t default_buf = wctx_alloc_tensor_group(default_buft, default_tensors);
            if (!default_tensors.empty() && !default_buf) {
                ggml_backend_buffer_free(repack_buf);
                qt_log(QT_LOG_ERROR, "[WeightCtx] FATAL: failed to allocate default backend buffer");
                return false;
            }
            if (default_buf) {
                ggml_backend_buffer_t bufs[2] = { default_buf, repack_buf };
                wctx->buffer                  = ggml_backend_multi_buffer_alloc_buffer(bufs, 2);
            } else {
                wctx->buffer = repack_buf;
            }
        }
    } else {
        wctx->buffer = ggml_backend_alloc_ctx_tensors(wctx->ctx, backend);
    }

    if (!wctx->buffer) {
        qt_log(QT_LOG_ERROR, "[WeightCtx] FATAL: failed to allocate backend buffer");
        return false;
    }
    // Mark as weight buffer so ggml_backend_sched assigns ops to the correct
    // backend based on weight location (avoids fallback through expansion).
    ggml_backend_buffer_set_usage(wctx->buffer, GGML_BACKEND_BUFFER_USAGE_WEIGHTS);

    // Group PendingCopy entries by tensor so multi-slice tensors (e.g. fused attn_qkv)
    // in CPU_REPACK receive a single contiguous full-tensor ggml_backend_tensor_set().
    std::unordered_map<struct ggml_tensor *, std::vector<size_t>> slices_by_tensor;
    slices_by_tensor.reserve(wctx->pending.size());
    for (size_t i = 0; i < wctx->pending.size(); ++i) {
        slices_by_tensor[wctx->pending[i].tensor].push_back(i);
    }

    size_t total        = 0;
    size_t repacked_cnt = 0;
    size_t repacked_sz  = 0;
    std::vector<uint8_t> assemble_buf;

    for (auto & kv : slices_by_tensor) {
        struct ggml_tensor *        t       = kv.first;
        const std::vector<size_t> & indices = kv.second;
        const bool is_repacked =
            (repack_buft != NULL && t->buffer != NULL && ggml_backend_buffer_get_type(t->buffer) == repack_buft);

        if (is_repacked) {
            const size_t full_sz = ggml_nbytes(t);
            if (indices.size() == 1 && wctx->pending[indices[0]].offset == 0 &&
                wctx->pending[indices[0]].nbytes == full_sz) {
                const auto & pc = wctx->pending[indices[0]];
                ggml_backend_tensor_set(t, pc.src, 0, full_sz);
            } else {
                assemble_buf.resize(full_sz);
                for (size_t idx : indices) {
                    const auto & pc = wctx->pending[idx];
                    memcpy(assemble_buf.data() + pc.offset, pc.src, pc.nbytes);
                }
                ggml_backend_tensor_set(t, assemble_buf.data(), 0, full_sz);
            }
            total += full_sz;
            repacked_cnt++;
            repacked_sz += full_sz;
        } else {
            for (size_t idx : indices) {
                const auto & pc = wctx->pending[idx];
                ggml_backend_tensor_set(pc.tensor, pc.src, pc.offset, pc.nbytes);
                total += pc.nbytes;
            }
        }
    }

    if (repacked_cnt > 0) {
        qt_log(QT_LOG_INFO, "[WeightCtx] Loaded %zu slices, %.1f MB (repacked %zu linear tensors, %.1f MB into CPU_REPACK)",
               wctx->pending.size(), (float) total / (1024 * 1024),
               repacked_cnt, (float) repacked_sz / (1024 * 1024));
    } else {
        qt_log(QT_LOG_INFO, "[WeightCtx] Loaded %zu tensors, %.1f MB into backend", wctx->pending.size(),
               (float) total / (1024 * 1024));
    }
    wctx->pending.clear();
    wctx->staging.clear();
    return true;
}

static void wctx_free(WeightCtx * wctx) {
    if (wctx->buffer) {
        ggml_backend_buffer_free(wctx->buffer);
    }
    if (wctx->ctx) {
        ggml_free(wctx->ctx);
    }
    wctx->buffer = NULL;
    wctx->ctx    = NULL;
}
