// 原尺寸磨皮。按预览蒙版跳过空块；每块只读取自己的卷积边界。
// 间隔一条后并行覆写，避免后续块读到已经磨皮的像素。
#include "parallel.h"
#include <jni.h>
#include <cmath>
#include <cstdint>
#include <condition_variable>

namespace {
struct Axis {
    int lo, hi, fraction, nearest;
    Axis(int i, int src, int dst) {
        double p = (i + .5) * src / dst;
        int q = int(std::clamp(p - .5, 0., double(src - 1)) * 1024 + .5);
        lo = q >> 10;
        hi = std::min(lo+1, src-1);
        fraction = q & 1023;
        nearest = int(p);
    }
};

// 与 PortraitMaskMapper 对齐：两次线性插值只舍入一次。
int sample(const uint8_t* src, const Axis& x, const Axis& y, int mw) {
    auto row = [&](int j) {
        auto* p = src + j*mw;
        return (p[x.lo]<<10) + (p[x.hi]-p[x.lo])*x.fraction;
    };
    int a = row(y.lo);
    return ((a<<10) + (row(y.hi)-a)*y.fraction + 524288) >> 20;
}

int reflect(int p, int n) {
    if (n == 1) return 0;
    while (p < 0 || p >= n) p = p < 0 ? -p : 2*n-2-p;
    return p;
}

struct Moment { double sum, square; };

struct Filter {
    float* rgb;
    int w, h, mw, mh, fine, farRadius, wide, nearRadius;
    float amount;
    const uint8_t *face, *body, *guard;
    const jbyte* bias;
    std::vector<Axis> xs, ys;

    bool active(int left, int top, int right, int bottom) const {
        for (int j=ys[top].lo; j<=ys[bottom-1].hi; ++j)
            for (int i=j*mw+xs[left].lo; i<=j*mw+xs[right-1].hi; ++i)
                if (face[i] || body[i]) return true;
        return false;
    }

    void tile(int left, int top, int right, int bottom, std::vector<float>& delta, Moment* table) const {
        delta.assign((right-left)*(bottom-top),0.f);
        const int pad = nearRadius, stride = right-left+2*pad+1;
        std::fill_n(table,stride,Moment{});
        for (int j=top-pad; j<bottom+pad; ++j) {
            const float* row = rgb + 3*w*reflect(j,h);
            Moment* out = table + (j-top+pad+1)*stride + 1;
            out[-1] = {};
            // 内部连续段独立转换亮度，避免逐像素反射检查和前缀和妨碍向量化。
            float light[192+2*90];
            const int first = left-pad, last = right+pad;
            auto gray = [&](int i) {
                const float* p = row+3*i;
                return p[0]*.299f+p[1]*.587f+p[2]*.114f;
            };
            for (int i=first; i<0; ++i) light[i-first]=gray(reflect(i,w));
            for (int i=std::max(0,first); i<std::min(w,last); ++i) light[i-first]=gray(i);
            for (int i=w; i<last; ++i) light[i-first]=gray(reflect(i,w));
            double sum=0, sq=0;
            for (int i=0; i<last-first; ++i,++out) {
                const float l = light[i];
                sum += l;
                sq += double(l)*l;
                *out = {sum+out[-stride].sum, sq+out[-stride].square};
            }
        }
        for (int j=top; j<bottom; ++j) {
            const Axis& y = ys[j];
            for (int i=left; i<right; ++i) {
                const Axis& x = xs[i];
                int f = sample(face,x,y,mw);
                float weight = f + .5f*sample(body,x,y,mw);
                if (!weight || sample(guard,x,y,mw)==255) continue;
                auto* p = table+(j-top+pad)*stride+i-left+pad;
                auto mean = [&](int r, double Moment::*field) {
                    int d = 2*r+1;
                    auto* a = p-r*(stride+1);
                    auto* b = a+d*stride;
                    return float(((b[d].*field-b[0].*field)-(a[d].*field-a[0].*field))/(d*d));
                };
                float high = mean(fine,&Moment::sum);
                auto correction = [&](int r) {
                    float base = mean(r,&Moment::sum);
                    float var = std::max(0.f, mean(r,&Moment::square)-base*base);
                    return (base-high)/(1.f+400.f*var);
                };
                float change = correction(wide);
                int factor = bias[y.nearest*mw+x.nearest];
                if (f && factor) {
                    float other = correction(factor>0 ? nearRadius : farRadius);
                    change += (other-change)*(std::abs(factor)/127.f)*(f/255.f);
                }
                delta[(j-top)*(right-left)+i-left] = change*amount*(weight/255.f);
            }
        }
    }

    void run(int rows) {
        for (int i=0; i<w; ++i) xs.emplace_back(i,mw,w);
        for (int i=0; i<h; ++i) ys.emplace_back(i,mh,h);
        // 每列独立保留两条修正量。第 j 条只需读取到 j-1，故可并行提交 j-2。
        constexpr int width = 192;
        const int columns = (w+width-1)/width;
        const int workers = std::min(8, columns);
        // 每个工作槽的积分表跨条带复用，只清零首行、首列。
        const int capacity = (width+2*nearRadius+1)*(rows+2*nearRadius+1);
        std::vector<std::vector<Moment>> tables(workers);
        std::vector<std::vector<float>> buffer(2*columns);
        // 一次渲染只启动一组工作线程。按完成块数推进条带，不依赖实际启动的线程数。
        std::mutex mutex;
        std::condition_variable ready;
        int next=0, done=0, line=0;
        const int end = h+2*rows;
        ct::parallelFor(workers,1,[&](size_t slot, size_t) {
            auto& table = tables[slot];
            try {
                for (;;) {
                    std::unique_lock<std::mutex> lock(mutex);
                    ready.wait(lock,[&] { return next<columns || line>=end; });
                    if (line>=end) return;
                    const int top=line, k=next++;
                    lock.unlock();
                    const int left = k*width, right = std::min(w,left+width);
                    auto& delta = buffer[k+((top/rows)&1)*columns];
                    if (!delta.empty()) {
                        const int prev = top-2*rows;
                        const float* d = delta.data();
                        for (int j=prev; j<std::min(h,prev+rows); ++j) {
                            float* p = rgb+3*(w*j+left);
                            for (int i=left; i<right; ++i, p+=3, ++d) {
                                if (*d == 0.f) continue;
                                for (int c=0; c<3; ++c)
                                    p[c] = std::clamp(p[c]+*d,0.f,1.f);
                            }
                        }
                        delta.clear();
                    }
                    if (top<h && active(left,top,right,std::min(h,top+rows))) {
                        table.resize(capacity);
                        tile(left,top,right,std::min(h,top+rows),delta,table.data());
                    }
                    lock.lock();
                    if (++done==columns) {
                        next=done=0;
                        line+=rows;
                        ready.notify_all();
                    }
                }
            } catch (...) {
                std::lock_guard<std::mutex> lock(mutex);
                line=end;
                ready.notify_all();
                throw;
            }
        });
    }
};
}

extern "C" JNIEXPORT void JNICALL
Java_com_colortrace_engine_NativeKernels_smoothTiles(
    JNIEnv* env, jobject, jlong addr, jint w, jint h, jint rows,
    jbyteArray face, jbyteArray body, jbyteArray guard, jbyteArray bias, jint mw, jint mh,
    jint fine, jint farRadius, jint wide, jint nearRadius, jfloat amount) {
    const jbyteArray arrays[] = {face, body, guard, bias};
    jbyte* ptr[4]{};
    int count = 0;
    if (addr && w>0 && h>0 && 3LL*w*h<=INT32_MAX && mw>0 && mh>0 &&
        fine>=0 && fine<=nearRadius && farRadius>0 && farRadius<=wide &&
        wide<=nearRadius && nearRadius<=90 && rows>=nearRadius && rows<=256) {
        for (; count<4; ++count) {
            auto a = arrays[count];
            if (!a || env->GetArrayLength(a)<1LL*mw*mh ||
                !(ptr[count]=env->GetByteArrayElements(a,nullptr))) break;
        }
    }
    bool ok = false;
    if (count==4) {
        try {
            Filter filter{reinterpret_cast<float*>(addr),w,h,mw,mh,fine,farRadius,wide,nearRadius,
                amount,reinterpret_cast<uint8_t*>(ptr[0]),reinterpret_cast<uint8_t*>(ptr[1]),
                reinterpret_cast<uint8_t*>(ptr[2]),ptr[3]};
            filter.run(rows);
            ok = true;
        } catch (...) { /* 已原地写入的条带不可重复处理。 */ }
    }
    for (int k=0; k<count; ++k) env->ReleaseByteArrayElements(arrays[k],ptr[k],JNI_ABORT);
    if (!ok && !env->ExceptionCheck())
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),"Skin smoothing failed");
}
