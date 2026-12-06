#include <jni.h>
#include <android/asset_manager_jni.h>
#include <android/bitmap.h>
#include <algorithm>
#include <string>
#include <vector>
#include "gpu.h"
#include "net.h"

static ncnn::Net* net = nullptr;
static bool gpuTried = false, gpuReady = false;
static const int SCALE = 4, PAD = 10;

static bool haveGpu() {
    if (!gpuTried) {
        gpuTried = true;
        ncnn::create_gpu_instance();
        gpuReady = ncnn::get_gpu_count() > 0;
    }
    return gpuReady;
}

// Returns 0 = failed, 1 = loaded for the processor, 2 = loaded for the graphics chip
extern "C" JNIEXPORT jint JNICALL
Java_com_oxvenzz_upscaleroffs_NativeUpscaler_load(JNIEnv* env, jobject, jobject assets, jstring name, jboolean allowGpu) {
    AAssetManager* mgr = AAssetManager_fromJava(env, assets);
    const char* chars = env->GetStringUTFChars(name, nullptr);
    std::string base(chars);
    env->ReleaseStringUTFChars(name, chars);
    delete net;
    net = new ncnn::Net();
    bool gpu = allowGpu && haveGpu();
    net->opt.use_vulkan_compute = gpu;
    if (net->load_param(mgr, (base + ".param").c_str()) != 0 ||
        net->load_model(mgr, (base + ".bin").c_str()) != 0) return 0;
    return gpu ? 2 : 1;
}

// Returns 0 = ok, 1 = cancelled, 2 = failed
extern "C" JNIEXPORT jint JNICALL
Java_com_oxvenzz_upscaleroffs_NativeUpscaler_process(JNIEnv* env, jobject, jobject src, jobject dst, jobject progress, jint tileSize) {
    if (!net) return 2;
    const int TILE = std::max(32, (int)tileSize);
    AndroidBitmapInfo in, out;
    if (AndroidBitmap_getInfo(env, src, &in) != 0 || AndroidBitmap_getInfo(env, dst, &out) != 0) return 2;
    if (in.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || out.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return 2;
    if (out.width != in.width * SCALE || out.height != in.height * SCALE) return 2;
    void *inPx, *outPx;
    if (AndroidBitmap_lockPixels(env, src, &inPx) != 0) return 2;
    if (AndroidBitmap_lockPixels(env, dst, &outPx) != 0) { AndroidBitmap_unlockPixels(env, src); return 2; }

    jmethodID report = env->GetMethodID(env->GetObjectClass(progress), "onProgress", "(II)Z");
    int w = in.width, h = in.height;
    int cols = (w + TILE - 1) / TILE, rows = (h + TILE - 1) / TILE;
    int done = 0, result = 0;
    std::vector<unsigned char> rgba;
    const float norm[3] = {1 / 255.f, 1 / 255.f, 1 / 255.f};
    const float denorm[3] = {255.f, 255.f, 255.f};

    for (int y = 0; y < h && result == 0; y += TILE) {
        for (int x = 0; x < w && result == 0; x += TILE) {
            // padded region around the tile, to hide seams
            int x0 = std::max(x - PAD, 0), y0 = std::max(y - PAD, 0);
            int x1 = std::min(x + TILE + PAD, w), y1 = std::min(y + TILE + PAD, h);
            ncnn::Mat input = ncnn::Mat::from_pixels_roi((const unsigned char*)inPx,
                ncnn::Mat::PIXEL_RGBA2RGB, w, h, in.stride, x0, y0, x1 - x0, y1 - y0);
            input.substract_mean_normalize(0, norm);

            ncnn::Extractor ex = net->create_extractor();
            ncnn::Mat output;
            if (ex.input("data", input) != 0 || ex.extract("output", output) != 0) { result = 2; break; }
            output.substract_mean_normalize(0, denorm);
            rgba.resize((size_t)output.w * output.h * 4);
            output.to_pixels(rgba.data(), ncnn::Mat::PIXEL_RGB2RGBA);

            int cw = (std::min(x + TILE, w) - x) * SCALE, ch = (std::min(y + TILE, h) - y) * SCALE;
            int ox = (x - x0) * SCALE, oy = (y - y0) * SCALE;
            for (int row = 0; row < ch; row++) {
                const unsigned char* from = rgba.data() + ((size_t)(oy + row) * output.w + ox) * 4;
                unsigned char* to = (unsigned char*)outPx + (size_t)(y * SCALE + row) * out.stride + (size_t)x * SCALE * 4;
                std::copy(from, from + cw * 4, to);
            }
            if (!env->CallBooleanMethod(progress, report, ++done, cols * rows)) result = 1;
            if (env->ExceptionCheck()) result = 2;
        }
    }
    AndroidBitmap_unlockPixels(env, src);
    AndroidBitmap_unlockPixels(env, dst);
    return result;
}

// Frees the model and the graphics memory right away
extern "C" JNIEXPORT void JNICALL
Java_com_oxvenzz_upscaleroffs_NativeUpscaler_release(JNIEnv*, jobject) {
    delete net;
    net = nullptr;
    if (gpuTried) {
        ncnn::destroy_gpu_instance();
        gpuTried = false;
        gpuReady = false;
    }
}
