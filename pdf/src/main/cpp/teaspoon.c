#include <android/bitmap.h>
#include <fpdfview.h>
#include <jni.h>
#include <stdlib.h>
#include <sys/stat.h>
#include <unistd.h>

// PDFium is not thread safe. Pdfium.kt documents the one-thread rule.

typedef struct {
    FPDF_FILEACCESS file; // PDFium reads from this until the document closes.
    int fd;
    FPDF_DOCUMENT pdf;
} Doc;

static int read_block(void *param, unsigned long pos, unsigned char *buf, unsigned long size) {
    int fd = ((Doc *) param)->fd;
    while (size > 0) {
        ssize_t n = pread64(fd, buf, size, (off64_t) pos);
        if (n <= 0) return 0;
        buf += n;
        pos += n;
        size -= n;
    }
    return 1;
}

static void free_doc(Doc *doc) {
    if (doc->pdf) FPDF_CloseDocument(doc->pdf);
    close(doc->fd);
    free(doc);
}

JNIEXPORT void JNICALL Java_dev_mrwick_pdf_Pdfium_init(JNIEnv *env, jobject self) {
    (void) env, (void) self;
    FPDF_InitLibrary();
}

JNIEXPORT jlong JNICALL Java_dev_mrwick_pdf_Pdfium_open(JNIEnv *env, jobject self, jint fd) {
    (void) env, (void) self;
    struct stat64 st;
    Doc *doc = calloc(1, sizeof(Doc));
    if (!doc || fstat64(fd, &st) != 0) {
        free(doc);
        close(fd);
        return -FPDF_ERR_FILE;
    }
    doc->fd = fd;
    doc->file.m_FileLen = (unsigned long) st.st_size;
    doc->file.m_GetBlock = read_block;
    doc->file.m_Param = doc;
    doc->pdf = FPDF_LoadCustomDocument(&doc->file, NULL);
    if (!doc->pdf) {
        jlong error = -(jlong) FPDF_GetLastError();
        free_doc(doc);
        return error;
    }
    return (jlong) (intptr_t) doc;
}

JNIEXPORT void JNICALL Java_dev_mrwick_pdf_Pdfium_close(JNIEnv *env, jobject self, jlong doc) {
    (void) env, (void) self;
    free_doc((Doc *) (intptr_t) doc);
}

// Returns width, height, width, height... in points.
JNIEXPORT jfloatArray JNICALL Java_dev_mrwick_pdf_Pdfium_pageSizes(JNIEnv *env, jobject self, jlong doc) {
    (void) self;
    FPDF_DOCUMENT pdf = ((Doc *) (intptr_t) doc)->pdf;
    int count = FPDF_GetPageCount(pdf);
    jfloatArray sizes = (*env)->NewFloatArray(env, count * 2);
    if (!sizes) return NULL;
    for (int i = 0; i < count; i++) {
        FS_SIZEF size = {0, 0};
        FPDF_GetPageSizeByIndexF(pdf, i, &size);
        (*env)->SetFloatArrayRegion(env, sizes, i * 2, 2, (jfloat[]) {size.width, size.height});
    }
    return sizes;
}

JNIEXPORT jboolean JNICALL Java_dev_mrwick_pdf_Pdfium_render(JNIEnv *env, jobject self, jlong doc, jint index, jobject bitmap,
                                                              jint left, jint top, jint width, jint height) {
    (void) self;
    AndroidBitmapInfo info;
    void *pixels;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != 0 || info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return JNI_FALSE;
    FPDF_PAGE page = FPDF_LoadPage(((Doc *) (intptr_t) doc)->pdf, index);
    if (!page) return JNI_FALSE;
    jboolean ok = JNI_FALSE;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) == 0) {
        FPDF_BITMAP target = FPDFBitmap_CreateEx((int) info.width, (int) info.height, FPDFBitmap_BGRA, pixels, (int) info.stride);
        if (target) {
            FPDFBitmap_FillRect(target, left, top, width, height, 0xFFFFFFFF);
            // Android wants RGBA and PDFium writes BGRA, so swap the bytes.
            FPDF_RenderPageBitmap(target, page, left, top, width, height, 0, FPDF_ANNOT | FPDF_REVERSE_BYTE_ORDER);
            FPDFBitmap_Destroy(target);
            ok = JNI_TRUE;
        }
        AndroidBitmap_unlockPixels(env, bitmap);
    }
    FPDF_ClosePage(page);
    return ok;
}
