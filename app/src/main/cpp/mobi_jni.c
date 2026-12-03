#include <jni.h>
#include <string.h>
#include <stdlib.h>
#include <stdio.h>
#include <android/log.h>
#include "mobi.h"

#define TAG "BookFlyMobi"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

static const char* get_ext(MOBIFiletype type) {
    switch (type) {
        case T_HTML: return "html";
        case T_CSS: return "css";
        case T_SVG: return "svg";
        case T_OPF: return "opf";
        case T_NCX: return "ncx";
        case T_JPG: return "jpg";
        case T_GIF: return "gif";
        case T_PNG: return "png";
        case T_BMP: return "bmp";
        case T_OTF: return "otf";
        case T_TTF: return "ttf";
        case T_MP3: return "mp3";
        case T_MPG: return "mpg";
        case T_PDF: return "pdf";
        default: return "dat";
    }
}

JNIEXPORT jint JNICALL
Java_com_reader_bookfly_reader_engine_MobiNative_extractToDir(
        JNIEnv *env, jobject thiz, jstring input_path, jstring output_dir) {

    const char *inPath = (*env)->GetStringUTFChars(env, input_path, NULL);
    const char *outDir = (*env)->GetStringUTFChars(env, output_dir, NULL);
    if (!inPath || !outDir) {
        if (inPath) (*env)->ReleaseStringUTFChars(env, input_path, inPath);
        if (outDir) (*env)->ReleaseStringUTFChars(env, output_dir, outDir);
        return -1;
    }

    LOGI("Opening: %s", inPath);

    MOBIData *m = mobi_init();
    if (!m) { LOGE("mobi_init failed"); goto fail; }

    FILE *file = fopen(inPath, "rb");
    if (!file) { LOGE("Cannot open file"); mobi_free(m); goto fail; }

    MOBI_RET ret = mobi_load_file(m, file);
    fclose(file);
    if (ret != MOBI_SUCCESS) { LOGE("mobi_load_file: %d", ret); mobi_free(m); goto fail; }

    MOBIRawml *rawml = mobi_init_rawml(m);
    if (!rawml) { LOGE("mobi_init_rawml failed"); mobi_free(m); goto fail; }

    ret = mobi_parse_rawml(rawml, m);
    if (ret != MOBI_SUCCESS) { LOGE("mobi_parse_rawml: %d", ret); mobi_free_rawml(rawml); mobi_free(m); goto fail; }

    int htmlCount = 0;
    char path[1024];

    /*
     * Write resources using their UID as filename.
     * libmobi's HTML references resources by UID, so filenames like
     * "resource_00123.jpg" will match the references after we fix the HTML.
     */
    MOBIPart *part = rawml->resources;
    while (part) {
        if (part->data && part->size > 0) {
            const char *ext = get_ext(part->type);
            snprintf(path, sizeof(path), "%s/%05zu.%s", outDir, part->uid, ext);
            FILE *out = fopen(path, "wb");
            if (out) {
                fwrite(part->data, 1, part->size, out);
                fclose(out);
            }
        }
        part = part->next;
    }

    /* Write CSS from flow using UID */
    part = rawml->flow;
    while (part) {
        if (part->data && part->size > 0 && part->type == T_CSS) {
            snprintf(path, sizeof(path), "%s/flow_%05zu.css", outDir, part->uid);
            FILE *out = fopen(path, "wb");
            if (out) { fwrite(part->data, 1, part->size, out); fclose(out); }
        }
        part = part->next;
    }

    /* Write HTML markup - no path fixing needed here, we'll do it in Kotlin
     * where we can properly parse HTML with Jsoup */
    part = rawml->markup;
    int partIdx = 0;
    while (part) {
        if (part->data && part->size > 0 && part->type == T_HTML) {
            snprintf(path, sizeof(path), "%s/part_%04d.html", outDir, partIdx);
            FILE *out = fopen(path, "wb");
            if (out) {
                fwrite(part->data, 1, part->size, out);
                fclose(out);
                htmlCount++;
            }
        }
        part = part->next;
        partIdx++;
    }

    /* Fallback: try flow if no markup */
    if (htmlCount == 0) {
        part = rawml->flow;
        partIdx = 0;
        while (part) {
            if (part->data && part->size > 0 && part->type == T_HTML) {
                snprintf(path, sizeof(path), "%s/flow_%04d.html", outDir, partIdx);
                FILE *out = fopen(path, "wb");
                if (out) {
                    fwrite(part->data, 1, part->size, out);
                    fclose(out);
                    htmlCount++;
                }
            }
            part = part->next;
            partIdx++;
        }
    }

    LOGI("Done. HTML: %d", htmlCount);

    mobi_free_rawml(rawml);
    mobi_free(m);
    (*env)->ReleaseStringUTFChars(env, input_path, inPath);
    (*env)->ReleaseStringUTFChars(env, output_dir, outDir);
    return htmlCount;

fail:
    (*env)->ReleaseStringUTFChars(env, input_path, inPath);
    (*env)->ReleaseStringUTFChars(env, output_dir, outDir);
    return -1;
}

JNIEXPORT jobjectArray JNICALL
Java_com_reader_bookfly_reader_engine_MobiNative_getMetadata(
        JNIEnv *env, jobject thiz, jstring input_path) {

    const char *inPath = (*env)->GetStringUTFChars(env, input_path, NULL);
    jclass strClass = (*env)->FindClass(env, "java/lang/String");
    jobjectArray result = (*env)->NewObjectArray(env, 2, strClass, (*env)->NewStringUTF(env, "Unknown"));
    if (!inPath) return result;

    MOBIData *m = mobi_init();
    if (!m) { (*env)->ReleaseStringUTFChars(env, input_path, inPath); return result; }

    FILE *file = fopen(inPath, "rb");
    if (!file) { mobi_free(m); (*env)->ReleaseStringUTFChars(env, input_path, inPath); return result; }

    MOBI_RET ret = mobi_load_file(m, file);
    fclose(file);

    if (ret == MOBI_SUCCESS) {
        char *title = mobi_meta_get_title(m);
        char *author = mobi_meta_get_author(m);
        if (title && strlen(title) > 0) {
            (*env)->SetObjectArrayElement(env, result, 0, (*env)->NewStringUTF(env, title));
            free(title);
        }
        if (author && strlen(author) > 0) {
            (*env)->SetObjectArrayElement(env, result, 1, (*env)->NewStringUTF(env, author));
            free(author);
        }
    }

    mobi_free(m);
    (*env)->ReleaseStringUTFChars(env, input_path, inPath);
    return result;
}
