#include <jni.h>
#include <cstdint>
#include <limits>
#include <memory>
#include <string>
#include <vector>
#include "CommonBinaryIo.hpp"
#include "ExFatVfsEngine.hpp"
#include "NativeLog.hpp"
#include "UnicodeTables.hpp"

namespace {

constexpr const char* LOG_TAG = "ExFatNativeBridge";

struct NativeExFatContext {
    usbadvance::ExFatVfsEngine engine;
    JavaVM* jvm = nullptr;
    jobject global_reader = nullptr;
};

// Converts JNI UTF-16 jstring to standard UTF-8 (handles emojis/surrogates cleanly without Modified UTF-8 issues)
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

// Converts standard UTF-8 to JNI jstring via UTF-16 (immune to ART CheckJNI Modified UTF-8 aborts)
jstring utf8ToJstring(JNIEnv* env, const std::string& utf8) {
    auto u16 = usbadvance::utf8ToUtf16Units(utf8);
    return env->NewString(reinterpret_cast<const jchar*>(u16.data()), static_cast<jsize>(u16.size()));
}

} // namespace

using namespace usbadvance;

extern "C" {

JNIEXPORT jlong JNICALL
Java_org_usbadvance_core_fs_nativebridge_ExFatNativeBridge_nativeMount(
    JNIEnv* env,
    jobject /* thiz */,
    jlong start_lba,
    jlong total_sectors,
    jint sector_size,
    jobject block_reader
) {
    if (!block_reader || start_lba < 0 || total_sectors <= 0 ||
        sector_size < 512 || sector_size > 4096 || !isPowerOfTwo(static_cast<uint32_t>(sector_size))) {
        USB_LOGE(LOG_TAG, "nativeMount: invalid arguments (sector_size=%d)", sector_size);
        return 0;
    }

    jclass reader_class = env->GetObjectClass(block_reader);
    if (!reader_class) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return 0;
    }
    jmethodID read_mid = env->GetMethodID(reader_class, "onReadSectors", "(JILjava/nio/ByteBuffer;)Z");
    env->DeleteLocalRef(reader_class);
    if (!read_mid) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        USB_LOGE(LOG_TAG, "nativeMount: failed to find onReadSectors method");
        return 0;
    }

    JavaVM* jvm = nullptr;
    if (env->GetJavaVM(&jvm) != JNI_OK || !jvm) {
        USB_LOGE(LOG_TAG, "nativeMount: failed to resolve JavaVM");
        return 0;
    }

    jobject global_reader = env->NewGlobalRef(block_reader);
    if (!global_reader) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return 0;
    }

    auto ctx = std::make_unique<NativeExFatContext>();
    ctx->jvm = jvm;
    ctx->global_reader = global_reader;

    const uint32_t u_sector_size = static_cast<uint32_t>(sector_size);

    ReadSectorsFn read_fn = [jvm, global_reader, read_mid, u_sector_size](
        uint64_t lba, uint32_t count, uint8_t* destination
    ) -> bool {
        uint64_t total_bytes = 0;
        if (count == 0 || !destination ||
            !safeMulU64(count, u_sector_size, total_bytes) ||
            total_bytes > static_cast<uint64_t>(std::numeric_limits<jint>::max())) {
            return false;
        }

        JNIEnv* thread_env = nullptr;
        bool must_detach = false;
        if (jvm->GetEnv(reinterpret_cast<void**>(&thread_env), JNI_VERSION_1_6) != JNI_OK) {
            if (jvm->AttachCurrentThread(&thread_env, nullptr) != JNI_OK || !thread_env) {
                return false;
            }
            must_detach = true;
        }

        jobject direct_buf = thread_env->NewDirectByteBuffer(destination, static_cast<jlong>(total_bytes));
        if (!direct_buf) {
            if (thread_env->ExceptionCheck()) thread_env->ExceptionClear();
            if (must_detach) jvm->DetachCurrentThread();
            return false;
        }

        jboolean res = thread_env->CallBooleanMethod(
            global_reader,
            read_mid,
            static_cast<jlong>(lba),
            static_cast<jint>(count),
            direct_buf
        );
        thread_env->DeleteLocalRef(direct_buf);

        if (thread_env->ExceptionCheck()) {
            thread_env->ExceptionDescribe();
            thread_env->ExceptionClear();
            res = JNI_FALSE;
        }

        if (must_detach) {
            jvm->DetachCurrentThread();
        }
        return (res == JNI_TRUE);
    };

    if (!ctx->engine.mount(read_fn, static_cast<uint64_t>(start_lba), static_cast<uint64_t>(total_sectors), u_sector_size)) {
        env->DeleteGlobalRef(ctx->global_reader);
        ctx->global_reader = nullptr;
        return 0;
    }

    return reinterpret_cast<jlong>(ctx.release());
}

JNIEXPORT void JNICALL
Java_org_usbadvance_core_fs_nativebridge_ExFatNativeBridge_nativeUnmount(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle
) {
    if (handle != 0) {
        auto* ctx = reinterpret_cast<NativeExFatContext*>(handle);
        ctx->engine.unmount();
        if (ctx->global_reader != nullptr) {
            env->DeleteGlobalRef(ctx->global_reader);
            ctx->global_reader = nullptr;
        }
        delete ctx;
    }
}

JNIEXPORT jstring JNICALL
Java_org_usbadvance_core_fs_nativebridge_ExFatNativeBridge_nativeGetVolumeLabel(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle
) {
    if (handle == 0) return utf8ToJstring(env, "USB ADVANCE");
    auto* ctx = reinterpret_cast<NativeExFatContext*>(handle);
    return utf8ToJstring(env, ctx->engine.getVolumeLabel());
}

JNIEXPORT jint JNICALL
Java_org_usbadvance_core_fs_nativebridge_ExFatNativeBridge_nativeGetClusterSize(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    if (handle == 0) return 0;
    auto* ctx = reinterpret_cast<NativeExFatContext*>(handle);
    return static_cast<jint>(ctx->engine.getClusterSize());
}

JNIEXPORT jint JNICALL
Java_org_usbadvance_core_fs_nativebridge_ExFatNativeBridge_nativeGetSectorSize(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    if (handle == 0) return 0;
    auto* ctx = reinterpret_cast<NativeExFatContext*>(handle);
    return static_cast<jint>(ctx->engine.getSectorSize());
}

JNIEXPORT jboolean JNICALL
Java_org_usbadvance_core_fs_nativebridge_ExFatNativeBridge_nativeListDirectory(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jstring jpath,
    jobject visitor
) {
    if (handle == 0 || !visitor) return JNI_FALSE;
    auto* ctx = reinterpret_cast<NativeExFatContext*>(handle);

    std::string path = jstringToUtf8(env, jpath);
    std::vector<ExFatNode> entries;
    if (!ctx->engine.listDirectory(path, entries)) {
        return JNI_FALSE;
    }

    jclass visitor_class = env->GetObjectClass(visitor);
    if (!visitor_class) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return JNI_FALSE;
    }
    // Exact 10-parameter descriptor matching Kotlin ExFatDirectoryVisitor.onEntry:
    // (name: String, sizeBytes: Long, isDirectory: Boolean, modifiedTimestamp: Long,
    //  isContiguous: Boolean, firstCluster: Long, isReadOnly: Boolean, isHidden: Boolean,
    //  isSystem: Boolean, validDataLength: Long) -> Unit
    jmethodID on_entry_mid = env->GetMethodID(
        visitor_class,
        "onEntry",
        "(Ljava/lang/String;JZJZJZZZJ)V"
    );
    env->DeleteLocalRef(visitor_class);

    if (!on_entry_mid) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        USB_LOGE(LOG_TAG, "nativeListDirectory: visitor missing onEntry method");
        return JNI_FALSE;
    }

    for (const auto& entry : entries) {
        jstring jname = utf8ToJstring(env, entry.name);
        if (!jname) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            return JNI_FALSE;
        }
        env->CallVoidMethod(
            visitor,
            on_entry_mid,
            jname,
            static_cast<jlong>(entry.size_bytes),
            static_cast<jboolean>(entry.is_directory),
            static_cast<jlong>(entry.modified_epoch_ms),
            static_cast<jboolean>(entry.no_fat_chain),
            static_cast<jlong>(entry.first_cluster),
            static_cast<jboolean>(entry.is_read_only),
            static_cast<jboolean>(entry.is_hidden),
            static_cast<jboolean>(entry.is_system),
            static_cast<jlong>(entry.valid_data_length)
        );
        env->DeleteLocalRef(jname);

        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
            return JNI_FALSE;
        }
    }

    return JNI_TRUE;
}

JNIEXPORT jint JNICALL
Java_org_usbadvance_core_fs_nativebridge_ExFatNativeBridge_nativeReadFile(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jlong first_cluster,
    jlong file_size,
    jlong valid_data_length,
    jboolean no_fat_chain,
    jlong file_offset,
    jobject destination_buffer,
    jint buffer_offset,
    jint read_length
) {
    if (handle == 0 || !destination_buffer || buffer_offset < 0 || read_length <= 0 ||
        file_offset < 0 || file_size < 0 || valid_data_length < 0 ||
        first_cluster < 0 || static_cast<uint64_t>(first_cluster) > 0xFFFFFFFFULL) {
        return -1;
    }

    auto* ctx = reinterpret_cast<NativeExFatContext*>(handle);

    auto* direct_address = static_cast<uint8_t*>(env->GetDirectBufferAddress(destination_buffer));
    if (!direct_address) {
        USB_LOGE(LOG_TAG, "nativeReadFile: destination_buffer is not a direct buffer");
        return -1;
    }

    jlong buffer_capacity = env->GetDirectBufferCapacity(destination_buffer);
    if (buffer_capacity < 0 ||
        static_cast<jlong>(buffer_offset) > buffer_capacity - static_cast<jlong>(read_length)) {
        USB_LOGE(LOG_TAG, "nativeReadFile: buffer bounds exceeded (%d + %d > %lld)",
                 buffer_offset, read_length, (long long)buffer_capacity);
        return -1;
    }

    ExFatNode node;
    node.first_cluster = static_cast<uint32_t>(first_cluster);
    node.size_bytes = static_cast<uint64_t>(file_size);
    node.valid_data_length = static_cast<uint64_t>(valid_data_length);
    node.no_fat_chain = static_cast<bool>(no_fat_chain);

    int64_t bytes_read = ctx->engine.readFile(
        node,
        static_cast<uint64_t>(file_offset),
        direct_address + buffer_offset,
        static_cast<size_t>(read_length)
    );

    return static_cast<jint>(bytes_read);
}

JNIEXPORT jboolean JNICALL
Java_org_usbadvance_core_fs_nativebridge_ExFatNativeBridge_nativeAnalyzeContiguity(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jlong first_cluster,
    jlong file_size,
    jboolean no_fat_chain,
    jobject visitor
) {
    if (handle == 0 || !visitor || file_size < 0 ||
        first_cluster < 0 || static_cast<uint64_t>(first_cluster) > 0xFFFFFFFFULL) {
        return JNI_FALSE;
    }
    auto* ctx = reinterpret_cast<NativeExFatContext*>(handle);

    ExFatNode node;
    node.first_cluster = static_cast<uint32_t>(first_cluster);
    node.size_bytes = static_cast<uint64_t>(file_size);
    node.no_fat_chain = static_cast<bool>(no_fat_chain);

    std::vector<ClusterExtent> extents;
    bool is_contiguous = false;
    if (!ctx->engine.analyzeContiguity(node, extents, is_contiguous)) {
        return JNI_FALSE;
    }

    jclass visitor_class = env->GetObjectClass(visitor);
    if (!visitor_class) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return JNI_FALSE;
    }
    jmethodID on_extent_mid = env->GetMethodID(visitor_class, "onExtent", "(JJJ)V");
    env->DeleteLocalRef(visitor_class);
    if (!on_extent_mid) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        USB_LOGE(LOG_TAG, "nativeAnalyzeContiguity: visitor missing onExtent method");
        return JNI_FALSE;
    }

    for (const auto& ext : extents) {
        uint64_t lba = ctx->engine.clusterToLba(ext.start_cluster);
        env->CallVoidMethod(
            visitor,
            on_extent_mid,
            static_cast<jlong>(ext.start_cluster),
            static_cast<jlong>(ext.cluster_count),
            static_cast<jlong>(lba)
        );
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return JNI_FALSE;
        }
    }

    return JNI_TRUE;
}

} // extern "C"
