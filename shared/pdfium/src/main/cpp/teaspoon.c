#define _GNU_SOURCE // For memmem.
#include <android/bitmap.h>
#include <fpdf_edit.h>
#include <fpdf_formfill.h>
#include <fpdf_ppo.h>
#include <fpdf_progressive.h>
#include <fpdf_save.h>
#include <fpdf_text.h>
#include <fpdfview.h>
#include <jni.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

// PDFium is not thread safe. Pdfium.kt documents the one-thread rule.

typedef struct {
    FPDF_FILEACCESS file; // PDFium reads from this until the document closes.
    int fd;
    char *password; // NULL if there is none. fresh_page needs it.
    size_t read; // Bytes that PDFium read since it loaded the document.
    size_t read_limit;
    FPDF_DOCUMENT pdf;
    FPDF_FORMFILLINFO form_info; // PDFium reads from this until the form closes.
    FPDF_FORMHANDLE form; // Draws the fields of a form. The page itself does not contain them.
    atomic_bool stop;
} Doc;

static int read_block(void *param, unsigned long pos, unsigned char *buf, unsigned long size) {
    int fd = ((Doc *) param)->fd;
    ((Doc *) param)->read += size;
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
    if (doc->form) FPDFDOC_ExitFormFillEnvironment(doc->form);
    if (doc->pdf) FPDF_CloseDocument(doc->pdf);
    close(doc->fd);
    free(doc->password);
    free(doc);
}

static int load(Doc *doc) {
    doc->read = 0;
    FPDF_DOCUMENT pdf = FPDF_LoadCustomDocument(&doc->file, doc->password);
    // A damaged file can need a full read to load, so the limit must be well above that.
    doc->read_limit = doc->read * 4 + 8 * 1024 * 1024;
    doc->read = 0;
    if (!pdf) return 0;
    if (doc->form) FPDFDOC_ExitFormFillEnvironment(doc->form);
    if (doc->pdf) FPDF_CloseDocument(doc->pdf);
    doc->pdf = pdf;
    doc->form_info.version = 2;
    doc->form = FPDFDOC_InitFormFillEnvironment(pdf, &doc->form_info);
    if (doc->form) FPDF_SetFormFieldHighlightAlpha(doc->form, 0); // The app only reads, so do not color the fields.
    return 1;
}

// PDFium keeps all that it reads until the document closes. A long scan would fill the memory of the
// phone, so load the document again from time to time. If that fails, the old one still works.
static FPDF_PAGE fresh_page(Doc *doc, int index) {
    if (doc->read > doc->read_limit) load(doc);
    return FPDF_LoadPage(doc->pdf, index);
}

JNIEXPORT void JNICALL Java_dev_mrwick_pdfium_Pdfium_init(JNIEnv *env, jobject self) {
    (void) env, (void) self;
    FPDF_InitLibrary();
}

JNIEXPORT jlong JNICALL Java_dev_mrwick_pdfium_Pdfium_open(JNIEnv *env, jobject self, jint fd, jbyteArray password) {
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
    if (password) {
        jsize length = (*env)->GetArrayLength(env, password);
        doc->password = calloc((size_t) length + 1, 1);
        if (doc->password) (*env)->GetByteArrayRegion(env, password, 0, length, (jbyte *) doc->password);
    }
    if (!load(doc)) {
        jlong error = -(jlong) FPDF_GetLastError();
        free_doc(doc);
        return error;
    }
    return (jlong) (intptr_t) doc;
}

JNIEXPORT void JNICALL Java_dev_mrwick_pdfium_Pdfium_close(JNIEnv *env, jobject self, jlong doc) {
    (void) env, (void) self;
    free_doc((Doc *) (intptr_t) doc);
}

JNIEXPORT void JNICALL Java_dev_mrwick_pdfium_Pdfium_forget(JNIEnv *env, jobject self, jlong doc) {
    (void) env, (void) self;
    load((Doc *) (intptr_t) doc);
}

// Returns width, height, width, height... in points.
JNIEXPORT jfloatArray JNICALL Java_dev_mrwick_pdfium_Pdfium_pageSizes(JNIEnv *env, jobject self, jlong doc) {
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

JNIEXPORT void JNICALL Java_dev_mrwick_pdfium_Pdfium_stop(JNIEnv *env, jobject self, jlong doc, jboolean stop) {
    (void) env, (void) self;
    atomic_store(&((Doc *) (intptr_t) doc)->stop, stop);
}

static FPDF_BOOL must_stop(IFSDK_PAUSE *pause) {
    return atomic_load(&((Doc *) pause->user)->stop);
}

JNIEXPORT jboolean JNICALL Java_dev_mrwick_pdfium_Pdfium_render(JNIEnv *env, jobject self, jlong handle, jint index, jobject bitmap,
                                                              jint left, jint top, jint width, jint height) {
    (void) self;
    Doc *doc = (Doc *) (intptr_t) handle;
    AndroidBitmapInfo info;
    void *pixels;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != 0 || info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return JNI_FALSE;
    FPDF_PAGE page = fresh_page(doc, index);
    if (!page) return JNI_FALSE;
    jboolean ok = JNI_FALSE;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) == 0) {
        FPDF_BITMAP target = FPDFBitmap_CreateEx((int) info.width, (int) info.height, FPDFBitmap_BGRA, pixels, (int) info.stride);
        if (target) {
            FPDFBitmap_FillRect(target, left, top, width, height, 0xFFFFFFFF);
            // Android wants RGBA and PDFium writes BGRA, so swap the bytes.
            const int flags = FPDF_ANNOT | FPDF_REVERSE_BYTE_ORDER;
            IFSDK_PAUSE pause = {1, must_stop, doc};
            int state = FPDF_RenderPageBitmap_Start(target, page, left, top, width, height, 0, flags, &pause);
            FPDF_RenderPage_Close(page);
            ok = state != FPDF_RENDER_TOBECONTINUED;
            if (ok && doc->form) {
                FPDF_FFLDraw(doc->form, target, page, left, top, width, height, 0, flags);
                FORM_OnBeforeClosePage(page, doc->form); // Drops what FPDF_FFLDraw keeps for the page.
            }
            FPDFBitmap_Destroy(target);
        }
        AndroidBitmap_unlockPixels(env, bitmap);
    }
    FPDF_ClosePage(page);
    return ok;
}

// Returns NULL if the page has no text. If not, returns 5 numbers for each box around a match: the
// number of the match on this page, then left, top, right and bottom from 0 to 1 across the page.
JNIEXPORT jfloatArray JNICALL Java_dev_mrwick_pdfium_Pdfium_find(JNIEnv *env, jobject self, jlong doc, jint index, jstring query) {
    (void) self;
    const int grid = 1000000;
    jfloatArray result = NULL;
    jfloat *boxes = NULL;
    int used = 0, room = 0;
    FPDF_PAGE page = fresh_page((Doc *) (intptr_t) doc, index);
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

JNIEXPORT jboolean JNICALL Java_dev_mrwick_pdfium_Pdfium_saveUnlocked(JNIEnv *env, jobject self, jlong doc, jint fd) {
    (void) env, (void) self;
    Out out = {{1, write_block}, fd};
    return FPDF_SaveAsCopy(((Doc *) (intptr_t) doc)->pdf, &out.base, FPDF_REMOVE_SECURITY) ? JNI_TRUE : JNI_FALSE;
}

// Puts page [index] of [marks] on top of [page], with the same top left corner and in the same size.
static int stamp(FPDF_DOCUMENT out, FPDF_PAGE page, FPDF_DOCUMENT marks, int index) {
    const int grid = 1000000;
    float width = FPDF_GetPageWidthF(page), height = FPDF_GetPageHeightF(page);
    double x, y, right_x, right_y, down_x, down_y;
    FS_SIZEF size;
    // These three corners also know the turn and the crop of the page.
    if (width <= 0 || height <= 0 || !FPDF_GetPageSizeByIndexF(marks, index, &size) ||
        !FPDF_DeviceToPage(page, 0, 0, grid, grid, 0, 0, 0, &x, &y) ||
        !FPDF_DeviceToPage(page, 0, 0, grid, grid, 0, grid, 0, &right_x, &right_y) ||
        !FPDF_DeviceToPage(page, 0, 0, grid, grid, 0, 0, grid, &down_x, &down_y)) return 0;
    double a = (right_x - x) / width, b = (right_y - y) / width, c = (x - down_x) / height, d = (y - down_y) / height;
    // The marks start at their bottom left corner.
    FS_MATRIX matrix = {(float) a, (float) b, (float) c, (float) d, (float) (x - c * size.height), (float) (y - d * size.height)};
    FPDF_XOBJECT form = FPDF_NewXObjectFromPage(out, marks, index);
    FPDF_PAGEOBJECT object = form ? FPDF_NewFormObjectFromXObject(form) : NULL;
    int ok = object && FPDFPageObj_SetMatrix(object, &matrix);
    if (ok) ok = FPDFPage_InsertObject(page, object); // Frees the object if it fails.
    else if (object) FPDFPageObj_Destroy(object);
    ok = ok && FPDFPage_GenerateContent(page);
    if (form) FPDF_CloseXObject(form);
    return ok;
}

// Puts the pages into one document, in the order of the arrays. [place] has room for [count] numbers.
static int build(FPDF_DOCUMENT out, Doc **docs, int doc_count, int base, const jint *sources, const jint *pages,
                 const jint *turns, FPDF_DOCUMENT marks, const jint *marked, int count, int *place, int *wanted, int *moved, int *copied) {
    int end = FPDF_GetPageCount(out);
    for (int i = 0; i < count; i++) if (sources[i] == base) place[i] = pages[i];
    // One import for each document. Page by page, each page would get its own copy of a shared font.
    for (int d = 0; d < doc_count; d++) {
        int used = 0;
        if (d == base) continue;
        for (int i = 0; i < count; i++) if (sources[i] == d) {
            wanted[used] = pages[i];
            place[i] = end + used++;
        }
        if (used && !FPDF_ImportPagesByIndex(out, docs[d]->pdf, wanted, (unsigned long) used, end)) return 0;
        if (docs[d]->read > 1 << 20) load(docs[d]); // The new document has its own copy now. Two would fill the memory.
        end += used;
        *copied |= used;
    }
    if (end != count) return 0;
    for (int i = 0; i < count; i++) *moved |= place[i] != i;
    if (*moved && !FPDF_MovePages(out, place, (unsigned long) count, 0)) return 0;
    for (int i = 0; i < count; i++) if (turns[i] || marked[i] >= 0) {
        FPDF_PAGE page = FPDF_LoadPage(out, i);
        if (!page) return 0;
        if (marked[i] >= 0 && !stamp(out, page, marks, marked[i])) {
            FPDF_ClosePage(page);
            return 0;
        }
        FPDFPage_SetRotation(page, (FPDFPage_GetRotation(page) + turns[i]) % 4);
        FPDF_ClosePage(page);
    }
    return 1;
}

static int has(const char *from, const char *to, const char *key) {
    return memmem(from, (size_t) (to - from), key, strlen(key)) != NULL;
}

// A page can get its size, turn, fonts and images from a group of pages above it. PDFium does not think of this:
// a page that it moves to another group loses them, and a page that it copies takes the turn and the crop of its
// new group. This reads the groups in the file that PDFium wrote, where each one is plain text with a /Kids list.
static int keeps_groups(int fd, int moved, int copied) {
    struct stat info;
    if (!moved && !copied) return 1;
    if (fstat(fd, &info) || info.st_size <= 0 || (uint64_t) info.st_size > SIZE_MAX) return 0;
    char *data = mmap(NULL, (size_t) info.st_size, PROT_READ, MAP_SHARED, fd, 0);
    if (data == MAP_FAILED) return 0;
    const char *end = data + info.st_size, *at = data;
    int ok = 1;
    while (ok && (at = memmem(at, (size_t) (end - at), "/Kids", 5))) {
        const char *from = at, *to = memmem(at, (size_t) (end - at), "endobj", 6);
        while (from > data && memcmp(from, " obj", 4)) from--;
        if (!to) to = end;
        int turn = has(from, to, "/Rotate") || has(from, to, "/CropBox");
        if (copied && turn) ok = 0;
        if (moved && has(from, to, "/Parent") && (turn || has(from, to, "/MediaBox") || has(from, to, "/Resources"))) ok = 0;
        at = to;
    }
    munmap(data, (size_t) info.st_size);
    return ok;
}

JNIEXPORT jboolean JNICALL Java_dev_mrwick_pdfium_Pdfium_save(JNIEnv *env, jobject self, jint fd, jint base, jlongArray docs,
                                                               jintArray sources, jintArray pages, jintArray turns, jlong marks,
                                                               jintArray marked) {
    (void) self;
    int count = (*env)->GetArrayLength(env, pages), doc_count = (*env)->GetArrayLength(env, docs);
    jlong *handles = (*env)->GetLongArrayElements(env, docs, NULL);
    jint *s = (*env)->GetIntArrayElements(env, sources, NULL);
    jint *p = (*env)->GetIntArrayElements(env, pages, NULL);
    jint *t = (*env)->GetIntArrayElements(env, turns, NULL);
    jint *m = (*env)->GetIntArrayElements(env, marked, NULL);
    FPDF_DOCUMENT over = marks ? ((Doc *) (intptr_t) marks)->pdf : NULL;
    Doc **all = calloc((size_t) doc_count + 1, sizeof(Doc *));
    int *place = calloc((size_t) count * 2 + 1, sizeof(int));
    int ok = 0;
    if (!handles || !s || !p || !t || !m || !all || !place) goto done;
    for (int i = 0; i < doc_count; i++) all[i] = (Doc *) (intptr_t) handles[i];
    for (;;) {
        // Load the base again, because the screen still shows the one that is open.
        FPDF_DOCUMENT out = base < 0 ? FPDF_CreateNewDocument() : FPDF_LoadCustomDocument(&all[base]->file, all[base]->password);
        int moved = 0, copied = 0;
        Out to = {{1, write_block}, fd};
        ok = out && build(out, all, doc_count, base, s, p, t, over, m, count, place, place + count, &moved, &copied) &&
             FPDF_SaveAsCopy(out, &to.base, FPDF_REMOVE_SECURITY);
        if (out) FPDF_CloseDocument(out);
        if (base < 0 || (ok && keeps_groups(fd, moved, copied))) break;
        // Right pages matter more than bookmarks, so copy all pages into a new document.
        base = -1;
        if (ftruncate(fd, 0) || lseek(fd, 0, SEEK_SET)) {
            ok = 0;
            break;
        }
    }
done:
    free(place);
    free(all);
    if (m) (*env)->ReleaseIntArrayElements(env, marked, m, JNI_ABORT);
    if (t) (*env)->ReleaseIntArrayElements(env, turns, t, JNI_ABORT);
    if (p) (*env)->ReleaseIntArrayElements(env, pages, p, JNI_ABORT);
    if (s) (*env)->ReleaseIntArrayElements(env, sources, s, JNI_ABORT);
    if (handles) (*env)->ReleaseLongArrayElements(env, docs, handles, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}
