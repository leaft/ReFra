// SPDX-License-Identifier: Apache-2.0

#include <jni.h>
#include "_cgo_export.h"

JNIEXPORT jbyteArray JNICALL
Java_com_dot_gallery_cloud_pikpak_RcloneNative_request(JNIEnv *env, jclass clazz, jbyteArray input) {
    jbyte *bytes = (*env)->GetByteArrayElements(env, input, NULL);
    if (bytes == NULL) return NULL;
    int length;
    void *output = refraRcloneRequest((char *) bytes, (*env)->GetArrayLength(env, input), &length);
    (*env)->ReleaseByteArrayElements(env, input, bytes, JNI_ABORT);
    jbyteArray result = (*env)->NewByteArray(env, length);
    if (result != NULL) (*env)->SetByteArrayRegion(env, result, 0, length, output);
    free(output);
    return result;
}

JNIEXPORT jint JNICALL
Java_com_dot_gallery_cloud_pikpak_RcloneNative_read(JNIEnv *env, jclass clazz, jlong id,
                                                      jbyteArray dest, jint offset, jint length) {
    char buffer[32768];
    int count = refraRcloneRead(id, buffer, length < sizeof(buffer) ? length : sizeof(buffer));
    if (count > 0) (*env)->SetByteArrayRegion(env, dest, offset, count, (jbyte *) buffer);
    return count;
}
