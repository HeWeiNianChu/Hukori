#include <jni.h>
#include <stdint.h>

JNIEXPORT jobject JNICALL
Java_com_hewei_hukori_runtime_AndroidVirtualMethod_00024Native_resolve(
    JNIEnv *env, jobject unused, jclass target, jstring name, jstring descriptor) {
    (void)unused;
    const char *method_name = (*env)->GetStringUTFChars(env, name, NULL);
    if (method_name == NULL) return NULL;
    const char *signature = (*env)->GetStringUTFChars(env, descriptor, NULL);
    if (signature == NULL) {
        (*env)->ReleaseStringUTFChars(env, name, method_name);
        return NULL;
    }
    jmethodID method = (*env)->GetMethodID(env, target, method_name, signature);
    (*env)->ReleaseStringUTFChars(env, descriptor, signature);
    (*env)->ReleaseStringUTFChars(env, name, method_name);
    if (method == NULL) return NULL;
    return (*env)->ToReflectedMethod(env, target, method, JNI_FALSE);
}

JNIEXPORT jlong JNICALL
Java_com_hewei_hukori_runtime_AndroidVirtualMethod_00024Native_identity(
    JNIEnv *env, jobject unused, jobject method) {
    (void)unused;
    return (jlong)(uintptr_t)(*env)->FromReflectedMethod(env, method);
}
