#include <jni.h>
#include <android/asset_manager_jni.h>
#include <android/bitmap.h>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <mutex>
#include <string>
#include <thread>
#include <vector>
#include "cpu.h"
#include "gpu.h"
#include "net.h"

// Two copies of the model can be loaded: one for the processor, one for the graphics chip.
// In "CPU+GPU" mode both work on different tiles of the same image at the same time.
static ncnn::Net* netCpu = nullptr;
static ncnn::Net* netGpu = nullptr;
static bool gpuTried = false, gpuReady = false;
static std::atomic<bool> gpuPaused{false};
static const int SCALE = 4, PAD = 10;

static bool haveGpu() {
    if (!gpuTried) {
        gpuTried = true;
        ncnn::create_gpu_instance();
        gpuReady = ncnn::get_gpu_count() > 0;
    }
    return gpuReady;
}

static bool loadNet(ncnn::Net*& slot, AAssetManager* mgr, const std::string& base, bool vulkan) {
    delete slot;
    slot = new ncnn::Net();
    slot->opt.use_vulkan_compute = vulkan;
    if (slot->load_param(mgr, (base + ".param").c_str()) != 0 ||
        slot->load_model(mgr, (base + ".bin").c_str()) != 0) {
        delete slot;
        slot = nullptr;
        return false;
    }
    return true;
}

// Returns a bit mask: 1 = loaded for the processor, 2 = loaded for the graphics chip, 0 = nothing loaded
extern "C" JNIEXPORT jint JNICALL
Java_com_oxvenzz_upscaleroffs_NativeUpscaler_load(JNIEnv* env, jobject, jobject assets, jstring name,
                                                  jboolean wantGpu, jboolean wantCpu) {
    AAssetManager* mgr = AAssetManager_fromJava(env, assets);
    const char* chars = env->GetStringUTFChars(name, nullptr);
    std::string base(chars);
    env->ReleaseStringUTFChars(name, chars);
    delete netCpu;
    netCpu = nullptr;
    delete netGpu;
    netGpu = nullptr;
    int mask = 0;
    if (wantCpu && loadNet(netCpu, mgr, base, false)) mask |= 1;
    if (wantGpu && haveGpu() && loadNet(netGpu, mgr, base, true)) mask |= 2;
    return mask;
}

namespace {

struct Job {
    const unsigned char* inPx = nullptr;
    unsigned char* outPx = nullptr;
    int w = 0, h = 0, inStride = 0, outStride = 0;
    int tile = 0, cols = 0, total = 0;
    std::atomic<int> next{0};      // next tile nobody has taken yet
    std::atomic<int> done{0};      // tiles finished
    std::atomic<int> finished{0};  // workers finished
    std::atomic<bool> cancel{false};
    std::atomic<bool> failed{false};
    std::mutex m;
    std::vector<int> retry;        // tiles the graphics chip could not do
};

const float kNorm[3] = {1 / 255.f, 1 / 255.f, 1 / 255.f};
const float kDenorm[3] = {255.f, 255.f, 255.f};

// Upscales one tile and writes it into the output image. Tiles never overlap in the output,
// so several threads can do this at the same time.
bool doTile(const Job& j, ncnn::Net* net, int threads, int idx, std::vector<unsigned char>& rgba) {
    const int x = (idx % j.cols) * j.tile, y = (idx / j.cols) * j.tile;
    // padded region around the tile, to hide seams
    const int x0 = std::max(x - PAD, 0), y0 = std::max(y - PAD, 0);
    const int x1 = std::min(x + j.tile + PAD, j.w), y1 = std::min(y + j.tile + PAD, j.h);
    ncnn::Mat input = ncnn::Mat::from_pixels_roi(j.inPx, ncnn::Mat::PIXEL_RGBA2RGB, j.w, j.h,
                                                 j.inStride, x0, y0, x1 - x0, y1 - y0);
    input.substract_mean_normalize(0, kNorm);

    ncnn::Extractor ex = net->create_extractor();
    if (threads > 0) ex.set_num_threads(threads);
    ncnn::Mat output;
    if (ex.input("data", input) != 0 || ex.extract("output", output) != 0) return false;
    // a model that is not 4x would write outside the image
    if (output.w != (x1 - x0) * SCALE || output.h != (y1 - y0) * SCALE) return false;
    output.substract_mean_normalize(0, kDenorm);
    rgba.resize((size_t)output.w * output.h * 4);
    output.to_pixels(rgba.data(), ncnn::Mat::PIXEL_RGB2RGBA);

    const int cw = (std::min(x + j.tile, j.w) - x) * SCALE, ch = (std::min(y + j.tile, j.h) - y) * SCALE;
    const int ox = (x - x0) * SCALE, oy = (y - y0) * SCALE;
    for (int row = 0; row < ch; row++) {
        const unsigned char* from = rgba.data() + ((size_t)(oy + row) * output.w + ox) * 4;
        unsigned char* to = j.outPx + (size_t)(y * SCALE + row) * j.outStride + (size_t)x * SCALE * 4;
        std::copy(from, from + (size_t)cw * 4, to);
    }
    return true;
}

void worker(Job* j, ncnn::Net* net, int threads, bool isGpu) {
    std::vector<unsigned char> rgba;
    while (!j->cancel.load() && j->done.load() < j->total) {
        if (isGpu) {
            // paused while the app is not in front (see the Kotlin side)
            while (gpuPaused.load() && !j->cancel.load() && j->done.load() < j->total)
                std::this_thread::sleep_for(std::chrono::milliseconds(50));
            if (j->cancel.load() || j->done.load() >= j->total) break;
        }
        int idx = -1;
        if (!isGpu) {
            std::lock_guard<std::mutex> lock(j->m);
            if (!j->retry.empty()) {
                idx = j->retry.back();
                j->retry.pop_back();
            }
        }
        if (idx < 0) {
            idx = j->next.fetch_add(1);
            if (idx >= j->total) break;
        }
        if (doTile(*j, net, threads, idx, rgba)) {
            j->done.fetch_add(1);
        } else if (isGpu) {
            // the graphics chip gives up: hand this tile to the processor
            std::lock_guard<std::mutex> lock(j->m);
            j->retry.push_back(idx);
            break;
        } else {
            j->failed.store(true);
            j->cancel.store(true);
            break;
        }
    }
    j->finished.fetch_add(1);
}

// Starts the workers and reports progress to Kotlin about ten times a second until they are done.
void runWorkers(JNIEnv* env, jobject progress, jmethodID report, Job& j, ncnn::Net* gpuNet,
                ncnn::Net* cpuNet, int threads, bool& userCancelled, bool& javaError) {
    j.finished.store(0);
    std::thread tg, tc;
    int n = 0;
    if (gpuNet) { tg = std::thread(worker, &j, gpuNet, 0, true); n++; }
    if (cpuNet) { tc = std::thread(worker, &j, cpuNet, threads, false); n++; }
    while (j.finished.load() < n) {
        std::this_thread::sleep_for(std::chrono::milliseconds(100));
        const jboolean keepGoing = env->CallBooleanMethod(progress, report, (jint)j.done.load(), (jint)j.total);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            javaError = true;
            j.cancel.store(true);
        } else if (!keepGoing) {
            userCancelled = true;
            j.cancel.store(true);
        }
    }
    if (tg.joinable()) tg.join();
    if (tc.joinable()) tc.join();
}

}  // namespace

// Returns 0 = ok, 1 = cancelled, 2 = failed
extern "C" JNIEXPORT jint JNICALL
Java_com_oxvenzz_upscaleroffs_NativeUpscaler_process(JNIEnv* env, jobject, jobject src, jobject dst, jobject progress,
                                                     jint tileSize, jint threads, jboolean useGpu, jboolean useCpu) {
    ncnn::Net* gpuNet = useGpu ? netGpu : nullptr;
    ncnn::Net* cpuNet = useCpu ? netCpu : nullptr;
    if (!gpuNet && !cpuNet) return 2;
    AndroidBitmapInfo in, out;
    if (AndroidBitmap_getInfo(env, src, &in) != 0 || AndroidBitmap_getInfo(env, dst, &out) != 0) return 2;
    if (in.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || out.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return 2;
    if (out.width != in.width * SCALE || out.height != in.height * SCALE) return 2;
    void *inPx, *outPx;
    if (AndroidBitmap_lockPixels(env, src, &inPx) != 0) return 2;
    if (AndroidBitmap_lockPixels(env, dst, &outPx) != 0) { AndroidBitmap_unlockPixels(env, src); return 2; }

    jmethodID report = env->GetMethodID(env->GetObjectClass(progress), "onProgress", "(II)Z");
    Job j;
    j.inPx = (const unsigned char*)inPx;
    j.outPx = (unsigned char*)outPx;
    j.w = in.width;
    j.h = in.height;
    j.inStride = in.stride;
    j.outStride = out.stride;
    j.tile = std::max(32, (int)tileSize);
    j.cols = (j.w + j.tile - 1) / j.tile;
    j.total = j.cols * ((j.h + j.tile - 1) / j.tile);
    gpuPaused.store(false);

    bool userCancelled = false, javaError = false;
    runWorkers(env, progress, report, j, gpuNet, cpuNet, threads, userCancelled, javaError);
    if (!userCancelled && !javaError && !j.failed.load() && j.done.load() < j.total && cpuNet) {
        // the graphics chip gave up on some tiles after the processor had already finished: do them now
        runWorkers(env, progress, report, j, nullptr, cpuNet, threads, userCancelled, javaError);
    }
    const int done = j.done.load();
    int result = 0;
    if (userCancelled) result = 1;
    else if (javaError || j.failed.load() || done < j.total) result = 2;
    if (result == 0) env->CallBooleanMethod(progress, report, (jint)done, (jint)j.total);
    if (env->ExceptionCheck()) env->ExceptionClear();

    AndroidBitmap_unlockPixels(env, src);
    AndroidBitmap_unlockPixels(env, dst);
    return result;
}

// While paused the graphics chip is left alone; the processor (if it is working too) carries on.
extern "C" JNIEXPORT void JNICALL
Java_com_oxvenzz_upscaleroffs_NativeUpscaler_setGpuPaused(JNIEnv*, jobject, jboolean paused) {
    gpuPaused.store(paused != 0);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_oxvenzz_upscaleroffs_NativeUpscaler_cpuCores(JNIEnv*, jobject) {
    return ncnn::get_cpu_count();
}

extern "C" JNIEXPORT jint JNICALL
Java_com_oxvenzz_upscaleroffs_NativeUpscaler_bigCores(JNIEnv*, jobject) {
    return ncnn::get_big_cpu_count();
}

// Times one 64x64 tile on the processor with the given number of threads (microseconds, -1 = failed).
// The first run is a warm-up and is not counted.
extern "C" JNIEXPORT jint JNICALL
Java_com_oxvenzz_upscaleroffs_NativeUpscaler_benchmark(JNIEnv*, jobject, jint threads) {
    if (!netCpu) return -1;
    ncnn::Mat in(64, 64, 3);
    in.fill(0.5f);
    long long micros = -1;
    for (int i = 0; i < 2; i++) {
        const auto t0 = std::chrono::steady_clock::now();
        ncnn::Extractor ex = netCpu->create_extractor();
        ex.set_num_threads(std::max(1, (int)threads));
        ncnn::Mat out;
        if (ex.input("data", in) != 0 || ex.extract("output", out) != 0) return -1;
        micros = std::chrono::duration_cast<std::chrono::microseconds>(std::chrono::steady_clock::now() - t0).count();
    }
    return (jint)std::min<long long>(micros, 2000000000LL);
}

// Frees the models and the graphics memory right away
extern "C" JNIEXPORT void JNICALL
Java_com_oxvenzz_upscaleroffs_NativeUpscaler_release(JNIEnv*, jobject) {
    delete netCpu;
    netCpu = nullptr;
    delete netGpu;
    netGpu = nullptr;
    if (gpuTried) {
        ncnn::destroy_gpu_instance();
        gpuTried = false;
        gpuReady = false;
    }
}
