// ColorTrace V2. One immutable texture pyramid shared by previews and exports.
#include "parallel.h"
#include <jni.h>
#include <array>
#include <cmath>
#include <cstdint>

namespace {
constexpr int side = 512, mask = side - 1, tile = 128, feather = 12;
using Field = std::array<float, side * side>;

uint32_t mix(uint32_t x) {
    x = x * 747796405u + 2891336453u;
    x = ((x >> ((x >> 28) + 4)) ^ x) * 277803737u;
    return (x >> 22) ^ x;
}

// Sum of four centered uniforms, unit variance, bounded tails.
float white(uint32_t x) {
    const uint32_t u = mix(x);
    return (int((u & 255) + ((u >> 8) & 255) + ((u >> 16) & 255) + (u >> 24)) - 510) / 147.8f;
}

struct Bank {
    Field level[4];
    float correlation[3];
    float fade[feather];

    Bank() {
        for (int i = 0; i < feather; ++i)
            fade[i] = std::sin((i + 0.5f) * 1.570796327f / feather);
        for (int i = 0; i < side * side; ++i) level[0][i] = white(i);
        std::vector<float> tmp(side * side);
        for (int k = 0; k < 4; ++k) {
            auto& dst = level[k];
            if (k) {
                const int d = 1 << (k - 1);
                const auto& src = level[k - 1];
                for (int y = 0; y < side; ++y) {
                    const int row = y * side;
                    for (int x = 0; x < side; ++x)
                        tmp[row+x] = src[row+((x+side-d)&mask)] + 2*src[row+x] + src[row+((x+d)&mask)];
                }
                for (int i = 0; i < side * side; ++i)
                    dst[i] = tmp[(i + (side-d)*side) % dst.size()] + 2*tmp[i] + tmp[(i+d*side) % dst.size()];
            }
            double sum = 0, sq = 0;
            for (float x : dst) { sum += x; sq += x*x; }
            const float mean = sum / dst.size();
            const float inv = 1.0 / std::sqrt(sq / dst.size() - mean*mean);
            double cov = 0;
            for (int i = 0; i < side * side; ++i) {
                dst[i] = (dst[i] - mean) * inv;
                if (k) cov += dst[i] * level[k-1][i];
            }
            if (k) correlation[k-1] = cov / dst.size();
        }
    }
};

// Artistic starting points, not measurements of specific film stocks.
struct Profile { float size, strength, fine, response; };
constexpr Profile profiles[] = {
    {1.00f, 1.00f, .72f, .80f}, // color negative
    { .76f,  .74f, .55f, 1.15f}, // portrait
    { .90f, 1.20f, .94f, .58f}, // monochrome texture
    {1.22f, 1.62f, .85f, .40f}, // high ISO
};

void apply(float* rgb, int width, int height, Profile p, float amount, float size, float rough,
           int w, int h) {
    static const Bank bank;
    const float scale = 3.f * std::pow(size, 0.86f / p.size);
    const int k = std::min(2, int(scale));
    const float b = scale - k, a = 1 - b;
    const float f = rough * p.fine;
    const float norm = std::sqrt((1-f*f) / (a*a + b*b + 2*a*b*bank.correlation[k]));
    float response[1024];
    for (int i = 0; i < 1024; ++i) {
        const float y = i / 1023.f;
        response[i] = amount * p.strength * (7.f/255.f) * std::pow(4*y*(1-y), p.response);
    }
    // Stable offsets while dragging controls. Overlap adjacent patches with
    // equal-power weights in both axes to avoid hard seams and periodic tiling.
    const auto seed = mix(uint32_t(w) * 65537u + h);
    auto phase = [=](int col, int row) {
        return mix(seed ^ (uint32_t(col)*397u + uint32_t(row)*65537u));
    };
    auto blend = [&](float* c, float noise) {
        const float luma = .2126f*c[0] + .7152f*c[1] + .0722f*c[2];
        const int tone = int(std::clamp(luma, 0.f, 1.f)*1023 + .5f);
        const float delta = noise * response[tone];
        for (int j = 0; j < 3; ++j) c[j] = std::clamp(c[j]+delta, 0.f, 1.f);
    };
    auto noiseRow = [&](int y, auto emit) {
            const int ty = y / tile, dy = y % tile;
            for (int left = 0; left < w; left += tile) {
                const int tx = left / tile;
                const auto here = phase(tx, ty), prev = phase(tx-1, ty);
                const auto above = phase(tx, ty-1), corner = phase(tx-1, ty-1);
                for (int x = left; x < std::min(left+tile, w); ++x) {
                    const int dx = x-left;
                    auto sample = [&](uint32_t shift) {
                        const int i = ((y + (shift >> 16)) & mask)*side + ((x+shift)&mask);
                        return a * bank.level[k][i] + b * bank.level[k+1][i];
                    };
                    auto row = [&](uint32_t cur, uint32_t old) {
                        float v = sample(cur);
                        return dx < feather ? v*bank.fade[dx] + sample(old)*bank.fade[feather-1-dx] : v;
                    };
                    float v = row(here, prev);
                    if (dy < feather)
                        v = v*bank.fade[dy] + row(above, corner)*bank.fade[feather-1-dy];
                    const auto index = std::size_t(y)*w+x;
                    emit(x, norm*v + f*white(seed + uint32_t(index)));
                }
            }
    };
    if (w == width && h == height) {
        ct::parallelFor(h, 16, [&](std::size_t begin, std::size_t end) {
            for (int y = int(begin); y < int(end); ++y)
                noiseRow(y, [&](int x, float v) { blend(rgb + (std::size_t(y)*w+x)*3, v); });
        });
        return;
    }
    // Integrate the actual export noise over each preview pixel. Compute overlaps
    // in integer coordinates so fractional ratios and the final row stay aligned.
    struct Span { int x; float left, right; };
    std::vector<Span> spans(w);
    for (int x = 0; x < w; ++x) {
        const int64_t a0 = int64_t(x)*width;
        const int i = int(a0 / w);
        const int first = std::min(width, w - int(a0 % w));
        spans[x] = {i, float(first)/w, float(width-first)/w};
    }
    ct::parallelFor(height, 8, [&](std::size_t begin, std::size_t end) {
        std::vector<float> sum(width);
        for (int j = int(begin); j < int(end); ++j) {
            std::fill(sum.begin(), sum.end(), 0.f);
            const int64_t low = int64_t(j)*h, high = low+h;
            for (int y = int(low/height); int64_t(y)*height < high; ++y) {
                const int64_t top = int64_t(y)*height;
                const float dy = float(std::min(top+height, high)-std::max(top, low))/h;
                noiseRow(y, [&](int x, float v) {
                    const auto s = spans[x];
                    sum[s.x] += v * dy * s.left;
                    if (s.right > 0) sum[s.x+1] += v * dy * s.right;
                });
            }
            for (int x = 0; x < width; ++x) blend(rgb + (std::size_t(j)*width+x)*3, sum[x]);
        }
    });
}
} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_com_colortrace_engine_NativeKernels_filmGrainV2(
    JNIEnv*, jobject, jlong address, jint w, jint h, jint style,
    jfloat amount, jfloat size, jfloat rough, jint targetW, jint targetH) {
    if (!address || w <= 0 || h <= 0 || style < 1 || style > 4 ||
        !(amount >= 0 && amount <= 1 && size >= 0 && size <= 1 && rough >= 0 && rough <= 1))
        return JNI_FALSE;
    if (targetW < w || targetH < h || int64_t(targetW)*targetH > 60000000LL) return JNI_FALSE;
    try {
        if (amount > 0) apply(reinterpret_cast<float*>(address), w, h, profiles[style-1],
                              amount, size, rough, targetW, targetH);
        return JNI_TRUE;
    } catch (...) { return JNI_FALSE; }
}
