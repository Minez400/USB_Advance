#include <jni.h>
#include <limits>
#include <string>
#include "CommonBinaryIo.hpp"
#include "ExFatFormatter.hpp"
#include "Ext4Formatter.hpp"
#include "FatFormatter.hpp"
#include "NativeLog.hpp"
#include "NtfsFormatter.hpp"
#include "UnicodeTables.hpp"

namespace {

constexpr const char* LOG_TAG = "UsbAdvanceNative";

// Explicit stable filesystem ABI IDs decoupled from Kotlin enum ordinal ordering
constexpr jint FS_ID_FAT16 = 0;
constexpr jint FS_ID_FAT32 = 1;
constexpr jint FS_ID_EXFAT = 2;
constexpr jint FS_ID_EXT4  = 3;
constexpr jint FS_ID_NTFS  = 4;

std::string jstringToUtf8(JNIEnv* env, jstring jstr) {
    if (!jstr) return "";
    jsize len = env->GetStringLength(jstr);
    if (len <= 0) return "";
    const jchar* chars = env->GetStringChars(jstr, nullptr);
    if (!chars) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return "";
    }
    std::string result = usbadvance::utf16ToUtf8(reinterpret_cast<const uint16_t*>(chars), static_cast<size_t>(len));
    env->ReleaseStringChars(jstr, chars);
    return result;
}

jstring utf8ToJstring(JNIEnv* env, const std::string& utf8) {
    auto u16 = usbadvance::utf8ToUtf16Units(utf8);
    return env->NewString(reinterpret_cast<const jchar*>(u16.data()), static_cast<jsize>(u16.size()));
}

} // namespace

using namespace usbadvance;

extern "C" JNIEXPORT jboolean JNICALL
Java_org_usbadvance_core_fs_nativebridge_NativeFormatBridge_nativeFormat(
    JNIEnv* env,
    jobject /* thiz */,
    jint fs_type_id,
    jlong start_lba,
    jlong sector_count,
    jint sector_size,
    jint cluster_size_bytes,
    jstring volume_label,
    jboolean quick_format,
    jboolean disable_journal,
    jobject io_callback
) {
    if (!io_callback || start_lba < 0 || sector_count <= 0 ||
        sector_size < 512 || sector_size > 4096 || !isPowerOfTwo(static_cast<uint32_t>(sector_size)) ||
        cluster_size_bytes < 0) {
        USB_LOGE(LOG_TAG, "nativeFormat: invalid parameters");
        return JNI_FALSE;
    }

    std::string label = jstringToUtf8(env, volume_label);

    NativeFormatParams params{
        .start_lba = static_cast<uint64_t>(start_lba),
        .sector_count = static_cast<uint64_t>(sector_count),
        .sector_size = static_cast<uint32_t>(sector_size),
        .cluster_size_bytes = static_cast<uint32_t>(cluster_size_bytes),
        .volume_label = label,
        .quick_format = static_cast<bool>(quick_format),
        .disable_journal = static_cast<bool>(disable_journal)
    };

    jclass callback_class = env->GetObjectClass(io_callback);
    if (!callback_class) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return JNI_FALSE;
    }

    jmethodID write_mid = env->GetMethodID(callback_class, "onWriteSectors", "(JILjava/nio/ByteBuffer;)Z");
    if (!write_mid) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(callback_class);
        USB_LOGE(LOG_TAG, "nativeFormat: failed to locate onWriteSectors");
        return JNI_FALSE;
    }

    jmethodID progress_mid = env->GetMethodID(callback_class, "onProgress", "(FLjava/lang/String;)V");
    env->DeleteLocalRef(callback_class);
    if (!progress_mid) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        USB_LOGE(LOG_TAG, "nativeFormat: failed to locate onProgress");
        return JNI_FALSE;
    }

    WriteSectorsFn write_fn = [&](uint64_t lba, uint32_t count, const uint8_t* data) -> bool {
        uint64_t total_bytes = 0;
        if (count == 0 || !data ||
            !safeMulU64(count, params.sector_size, total_bytes) ||
            total_bytes > static_cast<uint64_t>(std::numeric_limits<jint>::max())) {
            return false;
        }
        // Zero-copy direct ByteBuffer wrapping the native buffer (read-only by convention on Kotlin side)
        jobject direct_buf = env->NewDirectByteBuffer(
            const_cast<uint8_t*>(data),
            static_cast<jlong>(total_bytes)
        );
        if (!direct_buf) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            return false;
        }

        jboolean result = env->CallBooleanMethod(
            io_callback,
            write_mid,
            static_cast<jlong>(lba),
            static_cast<jint>(count),
            direct_buf
        );
        env->DeleteLocalRef(direct_buf);

        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
            return false;
        }
        return (result == JNI_TRUE);
    };

    ProgressFn progress_fn = [&](float percentage, const std::string& description) {
        jstring jdesc = utf8ToJstring(env, description);
        if (!jdesc) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            return;
        }
        env->CallVoidMethod(io_callback, progress_mid, static_cast<jfloat>(percentage), jdesc);
        env->DeleteLocalRef(jdesc);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
    };

    bool success = false;
    switch (fs_type_id) {
        case FS_ID_FAT16:
            success = FatFormatter::formatFat16(params, write_fn, progress_fn);
            break;
        case FS_ID_FAT32:
            success = FatFormatter::formatFat32(params, write_fn, progress_fn);
            break;
        case FS_ID_EXFAT:
            success = ExFatFormatter::format(params, write_fn, progress_fn);
            break;
        case FS_ID_EXT4:
            success = Ext4Formatter::format(params, write_fn, progress_fn);
            break;
        case FS_ID_NTFS:
            success = NtfsFormatter::format(params, write_fn, progress_fn);
            break;
        default:
            USB_LOGE(LOG_TAG, "nativeFormat: unknown filesystem ID %d", fs_type_id);
            return JNI_FALSE;
    }

    return success ? JNI_TRUE : JNI_FALSE;
}
