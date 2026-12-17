/*
 * SPDX-FileCopyrightText: oddlyspaced
 * SPDX-License-Identifier: Apache-2.0
 */

#include <jni.h>

#include <string>

#include "summarizer_core.h"

namespace {

std::string to_string(JNIEnv* env, jstring value) {
    if (value == nullptr) return {};
    const char* chars = env->GetStringUTFChars(value, nullptr);
    std::string out(chars ? chars : "");
    if (chars) env->ReleaseStringUTFChars(value, chars);
    return out;
}

evolution::Summarizer* from_handle(jlong handle) {
    return reinterpret_cast<evolution::Summarizer*>(handle);
}

jlong native_load(JNIEnv* env, jclass, jstring path, jint threads) {
    auto* summarizer = new evolution::Summarizer();
    std::string error;
    if (!summarizer->load(to_string(env, path), threads, &error)) {
        delete summarizer;
        return 0;
    }
    return reinterpret_cast<jlong>(summarizer);
}

jstring native_generate(JNIEnv* env, jclass, jlong handle, jstring system, jstring user,
                        jint max_tokens) {
    evolution::Summarizer* summarizer = from_handle(handle);
    if (summarizer == nullptr) return nullptr;
    std::string error;
    std::string out = summarizer->generate(to_string(env, system), to_string(env, user),
                                           max_tokens, &error);
    if (out.empty()) return nullptr;
    // Model output can contain bytes that are not valid modified UTF-8; go through
    // a byte array so the platform decoder replaces them instead of aborting.
    jbyteArray bytes = env->NewByteArray(static_cast<jsize>(out.size()));
    env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(out.size()),
                            reinterpret_cast<const jbyte*>(out.data()));
    jclass string_class = env->FindClass("java/lang/String");
    jmethodID ctor = env->GetMethodID(string_class, "<init>", "([BLjava/lang/String;)V");
    jstring charset = env->NewStringUTF("UTF-8");
    auto result = static_cast<jstring>(env->NewObject(string_class, ctor, bytes, charset));
    env->DeleteLocalRef(bytes);
    env->DeleteLocalRef(charset);
    env->DeleteLocalRef(string_class);
    return result;
}

void native_free(JNIEnv*, jclass, jlong handle) {
    delete from_handle(handle);
}

const JNINativeMethod kMethods[] = {
        {"nativeLoad", "(Ljava/lang/String;I)J", reinterpret_cast<void*>(native_load)},
        {"nativeGenerate", "(JLjava/lang/String;Ljava/lang/String;I)Ljava/lang/String;",
         reinterpret_cast<void*>(native_generate)},
        {"nativeFree", "(J)V", reinterpret_cast<void*>(native_free)},
};

}  // namespace

extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass clazz = env->FindClass("org/evolution/summarizer/llm/NativeSummarizer");
    if (clazz == nullptr) return JNI_ERR;
    if (env->RegisterNatives(clazz, kMethods, sizeof(kMethods) / sizeof(kMethods[0])) != 0) {
        return JNI_ERR;
    }
    return JNI_VERSION_1_6;
}
