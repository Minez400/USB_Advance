#pragma once

#ifdef __ANDROID__
#include <android/log.h>
#define USB_LOGI(tag, ...) __android_log_print(ANDROID_LOG_INFO, tag, __VA_ARGS__)
#define USB_LOGE(tag, ...) __android_log_print(ANDROID_LOG_ERROR, tag, __VA_ARGS__)
#else
#include <cstdio>
#define USB_LOGI(tag, ...) do { std::fprintf(stdout, "[I/%s] ", tag); std::fprintf(stdout, __VA_ARGS__); std::fprintf(stdout, "\n"); } while (0)
#define USB_LOGE(tag, ...) do { std::fprintf(stderr, "[E/%s] ", tag); std::fprintf(stderr, __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#endif
