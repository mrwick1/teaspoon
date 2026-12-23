#include <android/bitmap.h>
#include <fpdf_save.h>
#include <fpdf_text.h>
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

JNIEXPORT jlong JNICALL Java_dev_mrwick_pdf_Pdfium_open(JNIEnv *env, jobject self, jint fd, jbyteArray password) {
    (void) self;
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
    char *secret = NULL;
    if (password) {
        jsize length = (*env)->GetArrayLength(env, password);
        secret = calloc((size_t) length + 1, 1);
        if (secret) (*env)->GetByteArrayRegion(env, password, 0, length, (jbyte *) secret);
    }
    doc->pdf = FPDF_LoadCustomDocument(&doc->file, secret);
    free(secret);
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

// Returns NULL if the page has no text. If not, returns 5 numbers for each box around a match: the
// number of the match on this page, then left, top, right and bottom from 0 to 1 across the page.
JNIEXPORT jfloatArray JNICALL Java_dev_mrwick_pdf_Pdfium_find(JNIEnv *env, jobject self, jlong doc, jint index, jstring query) {
    (void) self;
    const int grid = 1000000;
    jfloatArray result = NULL;
    jfloat *boxes = NULL;
    int used = 0, room = 0;
    FPDF_PAGE page = FPDF_LoadPage(((Doc *) (intptr_t) doc)->pdf, index);
    FPDF_TEXTPAGE text = page ? FPDFText_LoadPage(page) : NULL;
    jsize length = (*env)->GetStringLength(env, query);
    jchar *words = calloc((size_t) length + 1, sizeof(jchar)); // PDFium needs the zero at the end.
    if (!text || !words || FPDFText_CountChars(text) <= 0) goto done;
    (*env)->GetStringRegion(env, query, 0, length, words);
    FPDF_SCHHANDLE search = FPDFText_FindStart(text, words, 0, 0);
    for (int match = 0; search && FPDFText_FindNext(search); match++) {
        int count = FPDFText_CountRects(text, FPDFText_GetSchResultIndex(search), FPDFText_GetSchCount(search));
        for (int i = 0; i < count; i++) {
            double left, top, right, bottom, l, t, r, b;
            int x1, y1, x2, y2;
            if (!FPDFText_GetRect(text, i, &left, &top, &right, &bottom)) continue;
            // Some PDFs place each letter alone. Join the letters of a line, so the mark has no seams.
            while (i + 1 < count && FPDFText_GetRect(text, i + 1, &l, &t, &r, &b) && b < top && t > bottom
                   && l - right < top - bottom && left - r < top - bottom) {
                left = l < left ? l : left;
                top = t > top ? t : top;
                right = r > right ? r : right;
                bottom = b < bottom ? b : bottom;
                i++;
            }
            // This also applies the rotation and the crop of the page.
            FPDF_PageToDevice(page, 0, 0, grid, grid, 0, left, top, &x1, &y1);
            FPDF_PageToDevice(page, 0, 0, grid, grid, 0, right, bottom, &x2, &y2);
            if (used + 5 > room) {
                jfloat *more = realloc(boxes, sizeof(jfloat) * (size_t) (room = room * 2 + 100));
                if (!more) break;
                boxes = more;
            }
            boxes[used++] = (jfloat) match;
            boxes[used++] = (jfloat) (x1 < x2 ? x1 : x2) / grid;
            boxes[used++] = (jfloat) (y1 < y2 ? y1 : y2) / grid;
            boxes[used++] = (jfloat) (x1 < x2 ? x2 : x1) / grid;
            boxes[used++] = (jfloat) (y1 < y2 ? y2 : y1) / grid;
        }
    }
    if (search) FPDFText_FindClose(search);
    result = (*env)->NewFloatArray(env, used);
    if (result && used) (*env)->SetFloatArrayRegion(env, result, 0, used, boxes);
done:
    free(words);
    free(boxes);
    if (text) FPDFText_ClosePage(text);
    if (page) FPDF_ClosePage(page);
    return result;
}

typedef struct {
    FPDF_FILEWRITE base;
    int fd;
} Out;

static int write_block(FPDF_FILEWRITE *self, const void *data, unsigned long size) {
    const char *from = data;
    while (size > 0) {
        ssize_t n = write(((Out *) self)->fd, from, size);
        if (n <= 0) return 0;
        from += n;
        size -= (unsigned long) n;
    }
    return 1;
}

JNIEXPORT jboolean JNICALL Java_dev_mrwick_pdf_Pdfium_saveUnlocked(JNIEnv *env, jobject self, jlong doc, jint fd) {
    (void) env, (void) self;
    Out out = {{1, write_block}, fd};
    return FPDF_SaveAsCopy(((Doc *) (intptr_t) doc)->pdf, &out.base, FPDF_REMOVE_SECURITY) ? JNI_TRUE : JNI_FALSE;
}
