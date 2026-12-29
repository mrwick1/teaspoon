#define _GNU_SOURCE // For memmem.
#include <android/bitmap.h>
#include <ctype.h>
#include <fpdf_annot.h>
#include <fpdf_doc.h>
#include <fpdf_edit.h>
#include <fpdf_flatten.h>
#include <fpdf_formfill.h>
#include <fpdf_ppo.h>
#include <fpdf_progressive.h>
#include <fpdf_save.h>
#include <fpdf_text.h>
#include <fpdf_transformpage.h>
#include <fpdfview.h>
#include <jni.h>
#include <math.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include <zlib.h>

// PDFium is not thread safe. Pdfium.kt documents the one-thread rule.

// What you filled in: 't' and a text, 'c' and 1 or 0 for a tick, 'i' and a 1 or 0 for each choice of a list,
// or 'x' to make the box empty and clear, so that it does not cover what is below it.
typedef struct {
    int page, field; // The field is its place in the annotations of the page.
    jchar *value;
} Answer;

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
    Answer *answers; // In the order in which you gave them. A new load of the document needs them again.
    int answer_count;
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

static void free_answers(Doc *doc) {
    for (int i = 0; i < doc->answer_count; i++) free(doc->answers[i].value);
    free(doc->answers);
    doc->answers = NULL;
    doc->answer_count = 0;
}

static void free_doc(Doc *doc) {
    free_answers(doc);
    if (doc->form) FPDFDOC_ExitFormFillEnvironment(doc->form);
    if (doc->pdf) FPDF_CloseDocument(doc->pdf);
    close(doc->fd);
    free(doc->password);
    free(doc);
}

static void answer(FPDF_FORMHANDLE form, FPDF_PAGE page, const Answer *to) {
    FPDF_ANNOTATION field = FPDFPage_GetAnnot(page, to->field);
    if (!field) return;
    // PDFium has no call that sets a field and also draws it, so do what a person does.
    if (FORM_SetFocusedAnnot(form, field)) {
        const jchar *value = to->value + 1;
        if (*to->value == 't' || *to->value == 'x') {
            FORM_SelectAllText(form, page);
            FORM_ReplaceSelection(form, page, value);
        } else if (*to->value == 'c') {
            if (FPDFAnnot_IsChecked(form, field) != (*value == '1')) FORM_OnChar(form, page, ' ', 0);
        } else if (*to->value == 'i') {
            int combo = FPDFAnnot_GetFormFieldType(form, field) == FPDF_FORMFIELD_COMBOBOX;
            for (int i = 0; value[i]; i++) if (value[i] == '1' || !combo) FORM_SetIndexSelected(form, page, i, value[i] == '1');
        }
        FORM_ForceToKillFocus(form); // Keeps the value and draws the field.
    }
    if (*to->value == 'x') FPDFAnnot_SetAP(field, FPDF_ANNOT_APPEARANCEMODE_NORMAL, (jchar[]) {' ', 0});
    FPDFPage_CloseAnnot(field);
}

static void fill(FPDF_DOCUMENT pdf, FPDF_FORMHANDLE form, const Doc *doc) {
    FPDF_PAGE page = NULL;
    for (int i = 0; form && i < doc->answer_count; i++) {
        const Answer *to = &doc->answers[i];
        if (!i || to->page != to[-1].page) {
            page = FPDF_LoadPage(pdf, to->page);
            if (page) FORM_OnAfterLoadPage(page, form);
        }
        if (page) answer(form, page, to);
        if (page && (i + 1 == doc->answer_count || to[1].page != to->page)) {
            FORM_OnBeforeClosePage(page, form);
            FPDF_ClosePage(page);
        }
    }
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
    fill(pdf, doc->form, doc);
    doc->read = 0;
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
                                                              jint left, jint top, jint width, jint height, jint from, jint to) {
    (void) self;
    Doc *doc = (Doc *) (intptr_t) handle;
    AndroidBitmapInfo info;
    void *pixels;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != 0 || info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return JNI_FALSE;
    if (from < 0) from = 0;
    if (to > (jint) info.height) to = (jint) info.height;
    if (from >= to) return JNI_TRUE;
    FPDF_PAGE page = fresh_page(doc, index);
    if (!page) return JNI_FALSE;
    jboolean ok = JNI_FALSE;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) == 0) {
        FPDF_BITMAP target = FPDFBitmap_CreateEx((int) info.width, to - from, FPDFBitmap_BGRA, (char *) pixels + (size_t) from * info.stride, (int) info.stride);
        top -= from;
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

typedef unsigned long (*GetText)(FPDF_FORMHANDLE, FPDF_ANNOTATION, FPDF_WCHAR *, unsigned long);

static jstring text_of(JNIEnv *env, GetText get, FPDF_FORMHANDLE form, FPDF_ANNOTATION field) {
    unsigned long size = get(form, field, NULL, 0); // In bytes, with the zero at the end.
    jchar *text = calloc(size / 2 + 1, sizeof(jchar));
    if (text) get(form, field, text, size);
    jstring result = text ? (*env)->NewString(env, text, size > 2 ? (jsize) (size / 2 - 1) : 0) : NULL;
    free(text);
    return result;
}

// The text in this part of the page, or NULL if it has no word.
static jstring words_in(JNIEnv *env, FPDF_TEXTPAGE text, double left, double top, double right, double bottom) {
    int length = FPDFText_GetBoundedText(text, left, top, right, bottom, NULL, 0), letters = 0;
    jchar *words = length > 0 ? calloc((size_t) length + 1, sizeof(jchar)) : NULL;
    if (!words) return NULL;
    length = FPDFText_GetBoundedText(text, left, top, right, bottom, words, length);
    for (int i = 0; i < length; i++) letters += words[i] > '9' && words[i] != '_';
    jstring result = letters > 1 ? (*env)->NewString(env, words, length) : NULL;
    free(words);
    return result;
}

// Many forms do not say what a box is for. The words next to it on the paper do: to the right of a tick, and
// close to the left, above or farther to the left of all others.
static jstring words_near(JNIEnv *env, FPDF_PAGE page, FPDF_TEXTPAGE text, const FS_RECTF *box, int tick) {
    double from = box->left - 200, to = box->right + 200;
    double low = box->bottom + 1, high = box->bottom + 14 < box->top ? box->bottom + 14 : box->top;
    if (!text) return NULL;
    // Words on the other side of another box belong to that box.
    for (int i = FPDFPage_GetAnnotCount(page) - 1; i >= 0; i--) {
        FPDF_ANNOTATION other = FPDFPage_GetAnnot(page, i);
        FS_RECTF at;
        if (other && FPDFAnnot_GetRect(other, &at) && at.top > low && at.bottom < high) {
            if (at.left >= box->right && at.left < to) to = at.left;
            if (at.right <= box->left && at.right > from) from = at.right;
        }
        if (other) FPDFPage_CloseAnnot(other);
    }
    if (tick) return words_in(env, text, box->right, box->top, to, box->bottom);
    jstring found = words_in(env, text, box->left - 6, high, box->left, low);
    if (!found) found = words_in(env, text, box->left, box->top + 9, box->right, box->top - 3);
    else (*env)->DeleteLocalRef(env, found), found = NULL;
    return found ? found : words_in(env, text, from, high, box->left, low);
}

static int put(JNIEnv *env, jobjectArray to, int place, jstring text) {
    if (!text) return 0;
    (*env)->SetObjectArrayElement(env, to, place, text);
    (*env)->DeleteLocalRef(env, text);
    return 1;
}

// Returns 5 texts for each field that you can fill in: numbers, name, label, value and choices. The first has the numbers that Form.kt reads.
JNIEXPORT jobjectArray JNICALL Java_dev_mrwick_pdfium_Pdfium_fieldTexts(JNIEnv *env, jobject self, jlong handle, jint index) {
    (void) self;
    const int grid = 1000000, hidden = FPDF_ANNOT_FLAG_HIDDEN | FPDF_ANNOT_FLAG_NOVIEW | FPDF_ANNOT_FLAG_READONLY;
    Doc *doc = (Doc *) (intptr_t) handle;
    FPDF_PAGE page = doc->form ? fresh_page(doc, index) : NULL;
    int count = page ? FPDFPage_GetAnnotCount(page) : 0, used = 0;
    if (page) FORM_OnAfterLoadPage(page, doc->form); // Without this, no box is ticked.
    FPDF_TEXTPAGE text = NULL;
    jclass string = (*env)->FindClass(env, "java/lang/String");
    jobjectArray all = (*env)->NewObjectArray(env, count * 5, string, NULL);
    for (int i = 0; all && i < count; i++) {
        FPDF_ANNOTATION field = FPDFPage_GetAnnot(page, i);
        FS_RECTF box;
        int type = field ? FPDFAnnot_GetFormFieldType(doc->form, field) : -1;
        int flags = type > FPDF_FORMFIELD_PUSHBUTTON ? FPDFAnnot_GetFormFieldFlags(doc->form, field) : FPDF_FORMFLAG_READONLY;
        int fixed = flags & FPDF_FORMFLAG_READONLY || (type == FPDF_FORMFIELD_SIGNATURE && FPDFAnnot_HasKey(field, "V"));
        if (!fixed && !(FPDFAnnot_GetFlags(field) & hidden) && FPDFAnnot_GetRect(field, &box)) {
            int x1, y1, x2, y2, choices = type == FPDF_FORMFIELD_COMBOBOX || type == FPDF_FORMFIELD_LISTBOX ? FPDFAnnot_GetOptionCount(doc->form, field) : 0;
            char numbers[200];
            float most = 0;
            jstring label = NULL;
            if (FPDFAnnot_GetFormFieldAlternateName(doc->form, field, NULL, 0) <= 2) {
                if (!text) text = FPDFText_LoadPage(page);
                label = words_near(env, page, text, &box, type == FPDF_FORMFIELD_CHECKBOX || type == FPDF_FORMFIELD_RADIOBUTTON);
            }
            FPDFAnnot_GetNumberValue(field, "MaxLen", &most);
            FPDF_PageToDevice(page, 0, 0, grid, grid, 0, box.left, box.top, &x1, &y1);
            FPDF_PageToDevice(page, 0, 0, grid, grid, 0, box.right, box.bottom, &x2, &y2);
            snprintf(numbers, sizeof(numbers), "%d %d %d %d %d %d %d %d %d %d", i, type, flags, FPDFAnnot_IsChecked(doc->form, field),
                     x1 < x2 ? x1 : x2, y1 < y2 ? y1 : y2, x1 < x2 ? x2 : x1, y1 < y2 ? y2 : y1, (int) most, label != NULL);
            // The choices, each with a 1 or 0 in front and a zero at the end.
            jchar *options = NULL;
            size_t length = 0;
            for (int o = 0; o < choices; o++) {
                unsigned long size = FPDFAnnot_GetOptionLabel(doc->form, field, o, NULL, 0) / 2;
                jchar *more = realloc(options, (length + size + 2) * sizeof(jchar));
                if (!more) break;
                options = more;
                options[length++] = FPDFAnnot_IsOptionSelected(doc->form, field, o) ? '1' : '0';
                if (size) FPDFAnnot_GetOptionLabel(doc->form, field, o, options + length, size * 2);
                length += size;
                if (!size) options[length++] = 0;
            }
            jstring list = (*env)->NewString(env, options ? options : (jchar[]) {0}, (jsize) length);
            free(options);
            if (!label) label = text_of(env, FPDFAnnot_GetFormFieldAlternateName, doc->form, field);
            int ok = put(env, all, used, (*env)->NewStringUTF(env, numbers)) &&
                     put(env, all, used + 1, text_of(env, FPDFAnnot_GetFormFieldName, doc->form, field)) &&
                     put(env, all, used + 2, label) &&
                     put(env, all, used + 3, text_of(env, FPDFAnnot_GetFormFieldValue, doc->form, field)) && put(env, all, used + 4, list);
            if (ok) used += 5;
        }
        if (field) FPDFPage_CloseAnnot(field);
    }
    if (text) FPDFText_ClosePage(text);
    if (page) {
        FORM_OnBeforeClosePage(page, doc->form);
        FPDF_ClosePage(page);
    }
    return all;
}

JNIEXPORT jboolean JNICALL Java_dev_mrwick_pdfium_Pdfium_fill(JNIEnv *env, jobject self, jlong handle, jintArray pages, jintArray fields,
                                                            jobjectArray values) {
    (void) self;
    Doc *doc = (Doc *) (intptr_t) handle;
    int count = (*env)->GetArrayLength(env, pages);
    free_answers(doc);
    doc->answers = calloc((size_t) count + 1, sizeof(Answer));
    for (int i = 0; doc->answers && i < count; i++) {
        jstring value = (*env)->GetObjectArrayElement(env, values, i);
        jsize length = (*env)->GetStringLength(env, value);
        Answer *to = &doc->answers[i];
        to->value = calloc((size_t) length + 2, sizeof(jchar)); // PDFium needs the zero at the end.
        if (!to->value) break;
        (*env)->GetStringRegion(env, value, 0, length, to->value);
        (*env)->GetIntArrayRegion(env, pages, i, 1, &to->page);
        (*env)->GetIntArrayRegion(env, fields, i, 1, &to->field);
        (*env)->DeleteLocalRef(env, value);
        doc->answer_count++;
    }
    return load(doc) && doc->answer_count == count ? JNI_TRUE : JNI_FALSE;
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

static int empty(FS_RECTF box) {
    return box.right <= box.left || box.top <= box.bottom;
}

// Returns NULL if the page has no text. If not, returns two things. A string has one line of text for each line on
// the page. Each line ends with a new line, and with a space before it if the next line starts a new word.
// Then 4 numbers for each line: left, top, right and bottom from 0 to 1 across the page.
JNIEXPORT jobjectArray JNICALL Java_dev_mrwick_pdfium_Pdfium_text(JNIEnv *env, jobject self, jlong doc, jint index) {
    (void) self;
    const int grid = 1000000;
    jobjectArray result = NULL;
    FPDF_PAGE page = fresh_page((Doc *) (intptr_t) doc, index);
    FPDF_TEXTPAGE text = page ? FPDFText_LoadPage(page) : NULL;
    int count = text ? FPDFText_CountChars(text) : 0;
    if (count < 0) count = 0;
    // Each character needs at most two places in the string, and its line can end with a space and a new line.
    jchar *words = malloc(sizeof(jchar) * ((size_t) count * 4 + 4));
    jfloat *boxes = malloc(sizeof(jfloat) * ((size_t) count * 4 + 4));
    int used = 0, lines = 0, start = 0, visible = 0, letters = 0;
    FS_RECTF line = {0, 0, 0, 0};
    if (!words || !boxes) goto done;
    for (int i = 0; i <= count; i++) {
        unsigned int c = i < count ? FPDFText_GetUnicode(text, i) : '\n';
        int hyphen = i < count && (c == 2 || c == 0xFFFE || FPDFText_IsHyphen(text, i) == 1); // It cuts a word in two.
        if (c == '\n' || hyphen) {
            if (visible && !empty(line)) {
                int x1, y1, x2, y2;
                // This also applies the rotation and the crop of the page.
                FPDF_PageToDevice(page, 0, 0, grid, grid, 0, line.left, line.top, &x1, &y1);
                FPDF_PageToDevice(page, 0, 0, grid, grid, 0, line.right, line.bottom, &x2, &y2);
                boxes[lines * 4] = (jfloat) (x1 < x2 ? x1 : x2) / grid;
                boxes[lines * 4 + 1] = (jfloat) (y1 < y2 ? y1 : y2) / grid;
                boxes[lines * 4 + 2] = (jfloat) (x1 < x2 ? x2 : x1) / grid;
                boxes[lines * 4 + 3] = (jfloat) (y1 < y2 ? y2 : y1) / grid;
                lines++;
                if (!hyphen && words[used - 1] != ' ') words[used++] = ' ';
                words[used++] = '\n';
                start = used;
            }
            used = start;
            visible = letters = 0;
            line = (FS_RECTF) {0, 0, 0, 0};
            continue;
        }
        if (c <= ' ' || c == 0xA0) {
            if (used > start && words[used - 1] != ' ') words[used++] = ' ';
            continue;
        }
        if (c > 0xFFFF) {
            words[used++] = (jchar) (0xD7C0 + (c >> 10));
            words[used++] = (jchar) (0xDC00 + (c & 0x3FF));
        } else {
            words[used++] = (jchar) c;
        }
        visible = 1;
        FS_RECTF box;
        // The loose box has the height of the font, so all lines of a paragraph have the same height.
        if (FPDFText_IsGenerated(text, i) == 1 || !FPDFText_GetLooseCharBox(text, i, &box) || empty(box)) continue;
        // A symbol often comes from a font with another height. Only letters and numbers say how high the line is.
        int letter = c < 0x80 ? isalnum((int) c) : c >= 0xC0 && c != 0xD7 && c != 0xF7 && (c < 0x2000 || c > 0x2BFF);
        if (empty(line)) line = box;
        if (letter && !letters) line.top = box.top, line.bottom = box.bottom;
        letters |= letter;
        if (box.left < line.left) line.left = box.left;
        if (box.right > line.right) line.right = box.right;
        if (letters && !letter) continue;
        if (box.top > line.top) line.top = box.top;
        if (box.bottom < line.bottom) line.bottom = box.bottom;
    }
    if (!lines) goto done;
    jstring string = (*env)->NewString(env, words, used);
    jfloatArray numbers = string ? (*env)->NewFloatArray(env, lines * 4) : NULL;
    if (!numbers) goto done;
    (*env)->SetFloatArrayRegion(env, numbers, 0, lines * 4, boxes);
    result = (*env)->NewObjectArray(env, 2, (*env)->FindClass(env, "java/lang/Object"), NULL);
    if (!result) goto done;
    (*env)->SetObjectArrayElement(env, result, 0, string);
    (*env)->SetObjectArrayElement(env, result, 1, numbers);
done:
    free(words);
    free(boxes);
    if (text) FPDFText_ClosePage(text);
    if (page) FPDF_ClosePage(page);
    return result;
}

// The box of a letter, a link or a word, from 0 to 1 across the page. This also applies the rotation and the crop of the page.
static void part_of_page(FPDF_PAGE page, double left, double top, double right, double bottom, jfloat *to) {
    const int grid = 1000000;
    int x1 = 0, y1 = 0, x2 = 0, y2 = 0;
    FPDF_PageToDevice(page, 0, 0, grid, grid, 0, left, top, &x1, &y1);
    FPDF_PageToDevice(page, 0, 0, grid, grid, 0, right, bottom, &x2, &y2);
    to[0] = (jfloat) (x1 < x2 ? x1 : x2) / grid;
    to[1] = (jfloat) (y1 < y2 ? y1 : y2) / grid;
    to[2] = (jfloat) (x1 < x2 ? x2 : x1) / grid;
    to[3] = (jfloat) (y1 < y2 ? y2 : y1) / grid;
}

// Two things for Kotlin, or NULL if one of them is missing.
static jobjectArray pair(JNIEnv *env, jobject first, jobject second) {
    jobjectArray both = first && second ? (*env)->NewObjectArray(env, 2, (*env)->FindClass(env, "java/lang/Object"), NULL) : NULL;
    if (!both) return NULL;
    (*env)->SetObjectArrayElement(env, both, 0, first);
    (*env)->SetObjectArrayElement(env, both, 1, second);
    return both;
}

static jfloatArray floats(JNIEnv *env, const jfloat *from, int count) {
    jfloatArray to = (*env)->NewFloatArray(env, count);
    if (to) (*env)->SetFloatArrayRegion(env, to, 0, count, from);
    return to;
}

// The text as it is in the page, and 4 numbers for each of its places: left, top, right and bottom. All are 0 for a place without a box.
JNIEXPORT jobjectArray JNICALL Java_dev_mrwick_pdfium_Pdfium_letters(JNIEnv *env, jobject self, jlong doc, jint index) {
    (void) self;
    FPDF_PAGE page = fresh_page((Doc *) (intptr_t) doc, index);
    FPDF_TEXTPAGE text = page ? FPDFText_LoadPage(page) : NULL;
    int count = text ? FPDFText_CountChars(text) : 0, used = 0;
    if (count < 0) count = 0;
    jchar *words = malloc(sizeof(jchar) * ((size_t) count * 2 + 1)); // A letter needs at most two places.
    jfloat *boxes = calloc((size_t) count * 8 + 1, sizeof(jfloat));
    for (int i = 0; words && boxes && i < count; i++) {
        unsigned int c = FPDFText_GetUnicode(text, i);
        FS_RECTF box;
        // This hyphen only cuts a word in two at the end of a line. The word goes on in the next one.
        if (c == 0 || c == 2 || c == 0xFFFE || c == '\r' || (c >= 0xD800 && c < 0xE000) || c > 0x10FFFF) continue;
        int places = c > 0xFFFF ? 2 : 1;
        if (FPDFText_IsGenerated(text, i) != 1 && FPDFText_GetLooseCharBox(text, i, &box) && !empty(box)) {
            for (int p = 0; p < places; p++) part_of_page(page, box.left, box.top, box.right, box.bottom, boxes + (used + p) * 4);
        }
        if (places == 2) words[used++] = (jchar) (0xD7C0 + (c >> 10));
        words[used++] = (jchar) (places == 2 ? 0xDC00 + (c & 0x3FF) : c);
    }
    jobjectArray result = used ? pair(env, (*env)->NewString(env, words, used), floats(env, boxes, used * 4)) : NULL;
    free(words);
    free(boxes);
    if (text) FPDFText_ClosePage(text);
    if (page) FPDF_ClosePage(page);
    return result;
}

// The number of the page that [dest] shows, plus how far down that page it starts. -1 if there is no such page.
static float place_of(FPDF_DOCUMENT pdf, FPDF_DEST dest) {
    int page = dest ? FPDFDest_GetDestPageIndex(pdf, dest) : -1;
    FPDF_BOOL has_x = 0, has_y = 0, has_zoom = 0;
    FS_FLOAT x, y, zoom;
    FS_SIZEF size;
    if (page < 0 || page >= FPDF_GetPageCount(pdf)) return -1;
    if (!FPDFDest_GetLocationInPage(dest, &has_x, &has_y, &has_zoom, &x, &y, &zoom) || !has_y || !FPDF_GetPageSizeByIndexF(pdf, page, &size)) return (float) page;
    float down = size.height > 0 ? 1 - y / size.height : 0;
    return (float) page + (down > 0 && down < 0.95f ? down : 0); // A turned page can give a number that makes no sense.
}

static float target(FPDF_DOCUMENT pdf, FPDF_DEST dest, FPDF_ACTION action) {
    if (!dest && action && FPDFAction_GetType(action) == PDFACTION_GOTO) dest = FPDFAction_GetDest(pdf, action);
    return place_of(pdf, dest);
}

typedef struct {
    jfloat *numbers; // 6 for each box: the number of its link, the place that the link goes to or -1, and the box.
    jstring *addresses; // NULL for a link inside the document.
    int boxes, box_room, links, link_room;
} Links;

static int add_box(Links *to, float place, const jfloat *box) {
    if (to->boxes == to->box_room) {
        jfloat *more = realloc(to->numbers, sizeof(jfloat) * 6 * (size_t) (to->box_room * 2 + 20));
        if (!more) return 0;
        to->numbers = more;
        to->box_room = to->box_room * 2 + 20;
    }
    jfloat *at = to->numbers + 6 * to->boxes++;
    at[0] = (jfloat) to->links;
    at[1] = place;
    memcpy(at + 2, box, 4 * sizeof(jfloat));
    return 1;
}

static int end_link(Links *to, jstring address) {
    if (to->links == to->link_room) {
        jstring *more = realloc(to->addresses, sizeof(jstring) * (size_t) (to->link_room * 2 + 20));
        if (!more) return 0;
        to->addresses = more;
        to->link_room = to->link_room * 2 + 20;
    }
    to->addresses[to->links++] = address;
    return 1;
}

// The address of [action]. It is in bytes, so each byte that is not plain ASCII gets the form with a percent sign.
static jstring address_of(JNIEnv *env, FPDF_DOCUMENT pdf, FPDF_ACTION action) {
    if (!action || FPDFAction_GetType(action) != PDFACTION_URI) return NULL;
    unsigned long size = FPDFAction_GetURIPath(pdf, action, NULL, 0);
    unsigned char *bytes = size > 1 && size < 10000 ? calloc(size, 1) : NULL;
    char *plain = bytes ? calloc(size * 3 + 1, 1) : NULL;
    jstring result = NULL;
    if (plain && FPDFAction_GetURIPath(pdf, action, bytes, size)) {
        char *to = plain;
        for (const unsigned char *c = bytes; *c; c++) to += sprintf(to, *c > ' ' && *c < 0x7F ? "%c" : "%%%02X", *c);
        result = (*env)->NewStringUTF(env, plain);
    }
    free(bytes);
    free(plain);
    return result;
}

// The links on a page: those that the file marks as a link, and then the web addresses that are only text.
JNIEXPORT jobjectArray JNICALL Java_dev_mrwick_pdfium_Pdfium_linksOf(JNIEnv *env, jobject self, jlong handle, jint index) {
    (void) self;
    const int most = 500; // Java can hold only so many texts at the same time.
    FPDF_PAGE page = fresh_page((Doc *) (intptr_t) handle, index);
    FPDF_DOCUMENT pdf = ((Doc *) (intptr_t) handle)->pdf;
    Links all = {0};
    jfloat box[4];
    int ok = page && (*env)->EnsureLocalCapacity(env, most + 10) == 0, at = 0;
    FPDF_LINK link;
    while (ok && all.links < most && FPDFLink_Enumerate(page, &at, &link)) {
        FS_RECTF r;
        FPDF_ACTION action = FPDFLink_GetAction(link);
        float place = target(pdf, FPDFLink_GetDest(pdf, link), action);
        jstring address = place < 0 ? address_of(env, pdf, action) : NULL;
        if ((place < 0 && !address) || !FPDFLink_GetAnnotRect(link, &r)) continue;
        part_of_page(page, r.left, r.top, r.right, r.bottom, box);
        ok = add_box(&all, place, box) && end_link(&all, address);
    }
    FPDF_TEXTPAGE text = ok ? FPDFText_LoadPage(page) : NULL;
    FPDF_PAGELINK web = text ? FPDFLink_LoadWebLinks(text) : NULL;
    int count = web ? FPDFLink_CountWebLinks(web) : 0;
    for (int i = 0; ok && i < count && all.links < most; i++) {
        int length = FPDFLink_GetURL(web, i, NULL, 0), rects = FPDFLink_CountRects(web, i);
        jchar *address = length > 1 && rects > 0 ? calloc((size_t) length + 1, sizeof(jchar)) : NULL;
        if (!address) continue;
        FPDFLink_GetURL(web, i, address, length);
        for (int r = 0; ok && r < rects; r++) {
            double left, top, right, bottom;
            if (!FPDFLink_GetRect(web, i, r, &left, &top, &right, &bottom)) continue;
            part_of_page(page, left, top, right, bottom, box);
            ok = add_box(&all, -1, box);
        }
        ok = ok && end_link(&all, (*env)->NewString(env, address, length - 1));
        free(address);
    }
    jobjectArray addresses = ok ? (*env)->NewObjectArray(env, all.links, (*env)->FindClass(env, "java/lang/String"), NULL) : NULL;
    for (int i = 0; addresses && i < all.links; i++) (*env)->SetObjectArrayElement(env, addresses, i, all.addresses[i]);
    jobjectArray result = addresses ? pair(env, addresses, floats(env, all.numbers, all.boxes * 6)) : NULL;
    free(all.numbers);
    free(all.addresses);
    if (web) FPDFLink_CloseWebLinks(web);
    if (text) FPDFText_ClosePage(text);
    if (page) FPDF_ClosePage(page);
    return result;
}

typedef struct {
    jobjectArray titles;
    jfloat numbers[2 * 5000]; // For each one its level and its place.
    int count, seen;
} Contents;

// A broken file can have a circle here, so there is a limit for the depth and for the count.
static void add_contents(JNIEnv *env, FPDF_DOCUMENT pdf, FPDF_BOOKMARK parent, int level, Contents *to) {
    const int most = 5000;
    for (FPDF_BOOKMARK mark = FPDFBookmark_GetFirstChild(pdf, parent); mark && to->seen < most; mark = FPDFBookmark_GetNextSibling(pdf, mark)) {
        to->seen++;
        float place = target(pdf, FPDFBookmark_GetDest(pdf, mark), FPDFBookmark_GetAction(mark));
        unsigned long size = FPDFBookmark_GetTitle(mark, NULL, 0); // In bytes, with the zero at the end.
        jchar *title = size > 2 && size < 100000 ? calloc(size / 2 + 1, sizeof(jchar)) : NULL;
        if (title && place >= 0) {
            FPDFBookmark_GetTitle(mark, title, size);
            if (put(env, to->titles, to->count, (*env)->NewString(env, title, (jsize) (size / 2 - 1)))) {
                to->numbers[to->count * 2] = (jfloat) level;
                to->numbers[to->count++ * 2 + 1] = place;
            }
        }
        free(title);
        if (level < 8) add_contents(env, pdf, mark, level + 1, to);
    }
}

JNIEXPORT jobjectArray JNICALL Java_dev_mrwick_pdfium_Pdfium_contentsOf(JNIEnv *env, jobject self, jlong doc) {
    (void) self;
    Contents *all = calloc(1, sizeof(Contents));
    if (!all) return NULL;
    all->titles = (*env)->NewObjectArray(env, 5000, (*env)->FindClass(env, "java/lang/String"), NULL);
    if (all->titles) add_contents(env, ((Doc *) (intptr_t) doc)->pdf, NULL, 0, all);
    jobjectArray result = all->count ? pair(env, all->titles, floats(env, all->numbers, all->count * 2)) : NULL;
    free(all);
    return result;
}

// Scripts such as Chinese and Thai put no spaces between words, so each of their letters counts as a word.
static int no_spaces(unsigned int c) {
    return (c >= 0x0E00 && c < 0x0F00) || (c >= 0x1000 && c < 0x10A0) || (c >= 0x1780 && c < 0x1800) || (c >= 0x2E80 && c < 0xAC00) || (c >= 0xF900 && c < 0xFB00) ||
           (c >= 0xFF00 && c < 0xFFF0) || (c >= 0x20000 && c < 0x40000);
}

JNIEXPORT jfloatArray JNICALL Java_dev_mrwick_pdfium_Pdfium_words(JNIEnv *env, jobject self, jlong doc, jint index) {
    (void) self;
    const int grid = 1000000;
    jfloatArray result = NULL;
    FPDF_PAGE page = fresh_page((Doc *) (intptr_t) doc, index);
    FPDF_TEXTPAGE text = page ? FPDFText_LoadPage(page) : NULL;
    int count = text ? FPDFText_CountChars(text) : 0, used = 0;
    if (count < 0) count = 0;
    jfloat *boxes = malloc(sizeof(jfloat) * ((size_t) count * 4 + 4));
    FS_RECTF word = {0, 0, 0, 0};
    for (int i = 0; boxes && i <= count; i++) {
        unsigned int c = i < count ? FPDFText_GetUnicode(text, i) : ' ';
        FS_RECTF box = {0, 0, 0, 0};
        int space = c <= ' ' || c == 0xA0 || c == 0xFFFE;
        if (!space && (FPDFText_IsGenerated(text, i) == 1 || !FPDFText_GetLooseCharBox(text, i, &box) || empty(box))) continue;
        if ((space || no_spaces(c)) && !empty(word)) {
            int x1, y1, x2, y2;
            // This also applies the rotation and the crop of the page.
            FPDF_PageToDevice(page, 0, 0, grid, grid, 0, word.left, word.top, &x1, &y1);
            FPDF_PageToDevice(page, 0, 0, grid, grid, 0, word.right, word.bottom, &x2, &y2);
            boxes[used++] = (jfloat) (x1 < x2 ? x1 : x2) / grid;
            boxes[used++] = (jfloat) (y1 < y2 ? y1 : y2) / grid;
            boxes[used++] = (jfloat) (x1 < x2 ? x2 : x1) / grid;
            boxes[used++] = (jfloat) (y1 < y2 ? y2 : y1) / grid;
            word = (FS_RECTF) {0, 0, 0, 0};
        }
        if (space) continue;
        if (empty(word)) word = box;
        if (box.left < word.left) word.left = box.left;
        if (box.right > word.right) word.right = box.right;
        if (box.top > word.top) word.top = box.top;
        if (box.bottom < word.bottom) word.bottom = box.bottom;
    }
    if (used) result = (*env)->NewFloatArray(env, used);
    if (result) (*env)->SetFloatArrayRegion(env, result, 0, used, boxes);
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

// Adds a highlight or a line as other PDF apps do, so that they can also change or remove it. [light] is as in Pdfium.kt.
static int highlight(FPDF_PAGE page, const jfloat *light) {
    const int grid = 1000000;
    int style = (int) light[1], count = (int) light[5];
    FPDF_ANNOTATION note = FPDFPage_CreateAnnot(page, style == 0 ? FPDF_ANNOT_HIGHLIGHT : style == 1 ? FPDF_ANNOT_UNDERLINE : FPDF_ANNOT_STRIKEOUT);
    // PDFium draws a line in the wrong place on a turned page, so this makes the picture of the lines itself.
    enum { MOST = 256 }; // Letters for one line. 5 numbers of 43 letters fit.
    char *lines = malloc((size_t) (count + 1) * MOST);
    unsigned short *wide = malloc((size_t) (count + 1) * MOST * sizeof(unsigned short));
    int length = lines ? snprintf(lines, MOST, "%.3f %.3f %.3f RG\n", light[2] / 255, light[3] / 255, light[4] / 255) : 0;
    FS_RECTF all = {0, 0, 0, 0};
    int ok = note && lines && wide && FPDFAnnot_SetFlags(note, FPDF_ANNOT_FLAG_PRINT) &&
             FPDFAnnot_SetColor(note, FPDFANNOT_COLORTYPE_Color, (unsigned) light[2], (unsigned) light[3], (unsigned) light[4], 255);
    for (int i = 0; ok && i < count; i++) {
        const jfloat *box = light + 6 + i * 4;
        double x[4], y[4];
        for (int c = 0; c < 4; c++) { // Top left, top right, bottom left and bottom right.
            FPDF_DeviceToPage(page, 0, 0, grid, grid, 0, (int) lroundf(box[c % 2 * 2] * grid), (int) lroundf(box[c / 2 * 2 + 1] * grid), &x[c], &y[c]);
            if ((!i && !c) || x[c] < all.left) all.left = (float) x[c];
            if ((!i && !c) || x[c] > all.right) all.right = (float) x[c];
            if ((!i && !c) || y[c] < all.bottom) all.bottom = (float) y[c];
            if ((!i && !c) || y[c] > all.top) all.top = (float) y[c];
        }
        FS_QUADPOINTSF points = {(float) x[0], (float) y[0], (float) x[1], (float) y[1], (float) x[2], (float) y[2], (float) x[3], (float) y[3]};
        ok = FPDFAnnot_AppendAttachmentPoints(note, &points);
        // The same numbers are in Mark.kt. The line goes from the left to the right side, [down] from 0 to 1 below the top.
        double high = hypot(x[2] - x[0], y[2] - y[0]), pen = fmin(high / 16, 2), down = style == 1 && high > 0 ? 1 - pen / high / 2 : 0.57;
        length += snprintf(lines + length, MOST, "%.3f w %.3f %.3f m %.3f %.3f l S\n", pen, x[0] + (x[2] - x[0]) * down, y[0] + (y[2] - y[0]) * down,
                           x[1] + (x[3] - x[1]) * down, y[1] + (y[3] - y[1]) * down);
    }
    ok = ok && FPDFAnnot_SetRect(note, &all);
    if (ok && style) {
        for (int i = 0; i <= length; i++) wide[i] = (unsigned char) lines[i];
        ok = FPDFAnnot_SetAP(note, FPDF_ANNOT_APPEARANCEMODE_NORMAL, wide);
    }
    free(lines);
    free(wide);
    if (note) FPDFPage_CloseAnnot(note);
    return ok;
}

// Some readers show only highlights that have a picture. PDFium makes one when it draws the page, so draw it next to a tiny bitmap.
static int add_pictures(FPDF_PAGE page) {
    FPDF_BITMAP tiny = FPDFBitmap_Create(1, 1, 0);
    if (!tiny) return 0;
    FPDF_RenderPageBitmap(tiny, page, 2, 2, 1, 1, 0, FPDF_ANNOT);
    FPDFBitmap_Destroy(tiny);
    return 1;
}

// Makes the boxes of a form a part of the page. A copied page is no form, and many readers do not show loose boxes.
static int flatten(FPDF_DOCUMENT out, int index) {
    FPDF_PAGE page = FPDF_LoadPage(out, index);
    if (!page) return 0;
    int boxes = 0, ok = 1;
    for (int i = FPDFPage_GetAnnotCount(page) - 1; i >= 0 && !boxes; i--) {
        FPDF_ANNOTATION box = FPDFPage_GetAnnot(page, i);
        boxes = box && FPDFAnnot_GetSubtype(box) == FPDF_ANNOT_WIDGET;
        if (box) FPDFPage_CloseAnnot(box);
    }
    if (boxes) ok = FPDFPage_Flatten(page, FLAT_NORMALDISPLAY) != FLATTEN_FAIL;
    FPDF_ClosePage(page);
    return ok;
}

// Puts the pages into one document, in the order of the arrays. [place] has room for [count] numbers.
static int build(FPDF_DOCUMENT out, Doc **docs, int doc_count, int base, const jint *sources, const jint *pages,
                 const jint *turns, FPDF_DOCUMENT marks, const jint *marked, const jfloat *lights, const jfloat *lights_end, int count, int *place, int *wanted, int *moved, int *copied) {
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
    for (int i = 0; i < count; i++) if (sources[i] != base && !flatten(out, i)) return 0;
    // Before the turns, because the places are from before them.
    for (const jfloat *at = lights; at < lights_end;) {
        int i = (int) *at, ok = 1;
        FPDF_PAGE page = FPDF_LoadPage(out, i);
        if (!page) return 0;
        for (; at < lights_end && (int) *at == i; at += 6 + (int) at[5] * 4) ok = ok && highlight(page, at);
        ok = ok && add_pictures(page);
        FPDF_ClosePage(page);
        if (!ok) return 0;
    }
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

// Some forms have a second copy of all fields in another format, XFA. Acrobat shows that copy, so it would not show your
// answers. PDFium cannot remove it, so this changes its name in the file that PDFium wrote. Readers skip an unknown name.
static int hide_xfa(int fd) {
    struct stat info;
    if (fstat(fd, &info) || info.st_size <= 0 || (uint64_t) info.st_size > SIZE_MAX) return 0;
    char *data = mmap(NULL, (size_t) info.st_size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (data == MAP_FAILED) return 0;
    char *end = data + info.st_size, *at = data;
    while ((at = memmem(at, (size_t) (end - at), "/XFA", 4))) {
        char *from = at, *to = memmem(at, (size_t) (end - at), "endobj", 6);
        while (from > data && memcmp(from, " obj", 4)) from--;
        if (!to) to = end;
        if (has(from, to, "/Fields") && !has(from, to, "stream") && memchr(" [\r\n", at[4], 4)) at[3] = '_';
        at += 4;
    }
    munmap(data, (size_t) info.st_size);
    return 1;
}

JNIEXPORT jboolean JNICALL Java_dev_mrwick_pdfium_Pdfium_save(JNIEnv *env, jobject self, jint fd, jint base, jlongArray docs,
                                                               jintArray sources, jintArray pages, jintArray turns, jlong marks,
                                                               jintArray marked, jfloatArray lights) {
    (void) self;
    int count = (*env)->GetArrayLength(env, pages), doc_count = (*env)->GetArrayLength(env, docs);
    jlong *handles = (*env)->GetLongArrayElements(env, docs, NULL);
    jint *s = (*env)->GetIntArrayElements(env, sources, NULL);
    jint *p = (*env)->GetIntArrayElements(env, pages, NULL);
    jint *t = (*env)->GetIntArrayElements(env, turns, NULL);
    jint *m = (*env)->GetIntArrayElements(env, marked, NULL);
    jfloat *l = (*env)->GetFloatArrayElements(env, lights, NULL);
    int light_size = (*env)->GetArrayLength(env, lights);
    FPDF_DOCUMENT over = marks ? ((Doc *) (intptr_t) marks)->pdf : NULL;
    Doc **all = calloc((size_t) doc_count + 1, sizeof(Doc *));
    int *place = calloc((size_t) count * 2 + 1, sizeof(int));
    int ok = 0;
    if (!handles || !s || !p || !t || !m || !l || !all || !place) goto done;
    for (int i = 0; i < doc_count; i++) all[i] = (Doc *) (intptr_t) handles[i];
    for (;;) {
        // Load the base again, because the screen still shows the one that is open.
        FPDF_DOCUMENT out = base < 0 ? FPDF_CreateNewDocument() : FPDF_LoadCustomDocument(&all[base]->file, all[base]->password);
        int moved = 0, copied = 0;
        Out to = {{1, write_block}, fd};
        int filled = out && base >= 0 && all[base]->answer_count;
        if (filled) {
            FPDF_FORMFILLINFO info = {.version = 2};
            FPDF_FORMHANDLE form = FPDFDOC_InitFormFillEnvironment(out, &info);
            fill(out, form, all[base]);
            if (form) FPDFDOC_ExitFormFillEnvironment(form);
        }
        ok = out && build(out, all, doc_count, base, s, p, t, over, m, l, l + light_size, count, place, place + count, &moved, &copied) &&
             FPDF_SaveAsCopy(out, &to.base, FPDF_REMOVE_SECURITY) && (!filled || hide_xfa(fd));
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
    if (l) (*env)->ReleaseFloatArrayElements(env, lights, l, JNI_ABORT);
    if (m) (*env)->ReleaseIntArrayElements(env, marked, m, JNI_ABORT);
    if (t) (*env)->ReleaseIntArrayElements(env, turns, t, JNI_ABORT);
    if (p) (*env)->ReleaseIntArrayElements(env, pages, p, JNI_ABORT);
    if (s) (*env)->ReleaseIntArrayElements(env, sources, s, JNI_ABORT);
    if (handles) (*env)->ReleaseLongArrayElements(env, docs, handles, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

static FS_MATRIX times(FS_MATRIX a, FS_MATRIX b) {
    FS_MATRIX to = {a.a * b.a + a.b * b.c, a.a * b.b + a.b * b.d, a.c * b.a + a.d * b.c, a.c * b.b + a.d * b.d,
                    a.e * b.a + a.f * b.c + b.e, a.e * b.b + a.f * b.d + b.f};
    return to;
}

// Calls [found] for each picture of the page, also in groups of objects, until it returns 0.
typedef int (*Found)(void *to, FPDF_PAGEOBJECT picture, int number, FS_MATRIX matrix);

static int each_picture(FPDF_PAGE page, FPDF_PAGEOBJECT group, FS_MATRIX matrix, int depth, int *number, Found found, void *to) {
    int count = group ? FPDFFormObj_CountObjects(group) : FPDFPage_CountObjects(page);
    for (int i = 0; i < count; i++) {
        FPDF_PAGEOBJECT object = group ? FPDFFormObj_GetObject(group, (unsigned long) i) : FPDFPage_GetObject(page, i);
        int type = object ? FPDFPageObj_GetType(object) : FPDF_PAGEOBJ_UNKNOWN;
        FS_MATRIX own;
        if ((type != FPDF_PAGEOBJ_IMAGE && type != FPDF_PAGEOBJ_FORM) || !FPDFPageObj_GetMatrix(object, &own)) continue;
        own = times(own, matrix);
        if (type == FPDF_PAGEOBJ_IMAGE ? !found(to, object, (*number)++, own)
                                       : depth < 20 && !each_picture(page, object, own, depth + 1, number, found, to)) return 0;
    }
    return 1;
}

static int walk(FPDF_PAGE page, Found found, void *to) {
    FS_MATRIX same = {1, 0, 0, 1, 0, 0};
    int number = 0;
    return each_picture(page, NULL, same, 0, &number, found, to);
}

typedef struct {
    unsigned long least;
    double *values;
    int count, room;
} Pictures;

static int note_picture(void *param, FPDF_PAGEOBJECT picture, int number, FS_MATRIX m) {
    Pictures *to = param;
    unsigned int width, height;
    unsigned long length = FPDFImageObj_GetImageDataRaw(picture, NULL, 0);
    if (length < to->least || !FPDFImageObj_GetImagePixelSize(picture, &width, &height)) return 1;
    unsigned char *data = malloc(length);
    if (!data) return 1;
    FPDFImageObj_GetImageDataRaw(picture, data, length);
    double sum = (double) crc32(0, data, (uInt) length);
    free(data);
    if (to->count == to->room) {
        int room = to->room * 2 + 8;
        double *more = realloc(to->values, (size_t) room * 7 * sizeof(double));
        if (!more) return 0;
        to->values = more;
        to->room = room;
    }
    double values[] = {number, width, height, hypot(m.a, m.b), hypot(m.c, m.d), (double) length, sum};
    memcpy(to->values + to->count++ * 7, values, sizeof(values));
    return 1;
}

JNIEXPORT jdoubleArray JNICALL Java_dev_mrwick_pdfium_Pdfium_pictures(JNIEnv *env, jobject self, jlong doc, jint index, jint least) {
    (void) self;
    Pictures found = {.least = (unsigned long) least};
    FPDF_PAGE page = fresh_page((Doc *) (intptr_t) doc, index);
    if (page) {
        walk(page, note_picture, &found);
        FPDF_ClosePage(page);
    }
    jdoubleArray result = (*env)->NewDoubleArray(env, found.count * 7);
    if (result && found.count) (*env)->SetDoubleArrayRegion(env, result, 0, found.count * 7, found.values);
    free(found.values);
    return result;
}

static void stretch(FS_RECTF *box, FS_MATRIX m, float x, float y) {
    float to_x = m.a * x + m.c * y + m.e, to_y = m.b * x + m.d * y + m.f;
    box->left = fminf(box->left, to_x);
    box->right = fmaxf(box->right, to_x);
    box->bottom = fminf(box->bottom, to_y);
    box->top = fmaxf(box->top, to_y);
}

static void cut(FS_RECTF *box, const FS_RECTF *to) {
    box->left = fmaxf(box->left, to->left);
    box->right = fminf(box->right, to->right);
    box->bottom = fmaxf(box->bottom, to->bottom);
    box->top = fminf(box->top, to->top);
}

static const FS_RECTF NOTHING = {INFINITY, -INFINITY, -INFINITY, INFINITY}; // left, top, right, bottom

// Makes [box] smaller, to the part of [object] that its clip path lets you see.
static void clip(FS_RECTF *box, FPDF_PAGEOBJECT object, FS_MATRIX matrix) {
    FPDF_CLIPPATH path = FPDFPageObj_GetClipPath(object);
    int count = path ? FPDFClipPath_CountPaths(path) : 0;
    for (int i = 0; i < count; i++) {
        FS_RECTF seen = NOTHING;
        int points = FPDFClipPath_CountPathSegments(path, i);
        for (int k = 0; k < points; k++) {
            float x, y;
            if (FPDFPathSegment_GetPoint(FPDFClipPath_GetPathSegment(path, i, k), &x, &y)) stretch(&seen, matrix, x, y);
        }
        if (points > 0) cut(box, &seen);
    }
}

typedef struct {
    jfloat *values;
    int used, room;
} Boxes;

static void picture_boxes(FPDF_PAGE page, FPDF_PAGEOBJECT group, FS_MATRIX matrix, FS_RECTF seen, int depth, Boxes *to) {
    const int grid = 1000000;
    int count = group ? FPDFFormObj_CountObjects(group) : FPDFPage_CountObjects(page);
    for (int i = 0; i < count; i++) {
        FPDF_PAGEOBJECT object = group ? FPDFFormObj_GetObject(group, (unsigned long) i) : FPDFPage_GetObject(page, i);
        int type = object ? FPDFPageObj_GetType(object) : FPDF_PAGEOBJ_UNKNOWN;
        FS_MATRIX own;
        if ((type != FPDF_PAGEOBJ_IMAGE && type != FPDF_PAGEOBJ_FORM) || !FPDFPageObj_GetMatrix(object, &own)) continue;
        own = times(own, matrix);
        FS_RECTF box = seen;
        clip(&box, object, matrix);
        if (type == FPDF_PAGEOBJ_FORM) {
            if (depth < 20) picture_boxes(page, object, own, box, depth + 1, to);
            continue;
        }
        FS_RECTF all = NOTHING; // A picture fills the square from 0 to 1 of its matrix.
        for (int k = 0; k < 4; k++) stretch(&all, own, (float) (k & 1), (float) (k >> 1));
        cut(&box, &all);
        if (!(box.left < box.right && box.bottom < box.top)) continue;
        if (to->used + 4 > to->room) {
            int room = to->room * 2 + 40;
            jfloat *more = realloc(to->values, sizeof(jfloat) * (size_t) room);
            if (!more) return;
            to->values = more;
            to->room = room;
        }
        int x1, y1, x2, y2;
        FPDF_PageToDevice(page, 0, 0, grid, grid, 0, box.left, box.top, &x1, &y1);
        FPDF_PageToDevice(page, 0, 0, grid, grid, 0, box.right, box.bottom, &x2, &y2);
        to->values[to->used++] = (jfloat) (x1 < x2 ? x1 : x2) / grid;
        to->values[to->used++] = (jfloat) (y1 < y2 ? y1 : y2) / grid;
        to->values[to->used++] = (jfloat) (x1 < x2 ? x2 : x1) / grid;
        to->values[to->used++] = (jfloat) (y1 < y2 ? y2 : y1) / grid;
    }
}

JNIEXPORT jfloatArray JNICALL Java_dev_mrwick_pdfium_Pdfium_pictureBoxes(JNIEnv *env, jobject self, jlong doc, jint index) {
    (void) self;
    Boxes boxes = {0};
    FS_RECTF seen;
    FPDF_PAGE page = fresh_page((Doc *) (intptr_t) doc, index);
    if (page) {
        if (FPDF_GetPageBoundingBox(page, &seen)) picture_boxes(page, NULL, (FS_MATRIX) {1, 0, 0, 1, 0, 0}, seen, 0, &boxes);
        FPDF_ClosePage(page);
    }
    jfloatArray result = (*env)->NewFloatArray(env, boxes.used);
    if (result && boxes.used) (*env)->SetFloatArrayRegion(env, result, 0, boxes.used, boxes.values);
    free(boxes.values);
    return result;
}

typedef struct {
    int number;
    FPDF_BITMAP bitmap;
} Wanted;

static int take_picture(void *param, FPDF_PAGEOBJECT picture, int number, FS_MATRIX matrix) {
    (void) matrix;
    Wanted *to = param;
    if (number != to->number) return 1;
    to->bitmap = FPDFImageObj_GetBitmap(picture);
    return 0;
}

// Each new dot is the average of all dots that it covers. Without this, thin letters in a scan would break.
static int scale(FPDF_BITMAP from, unsigned char *to, const AndroidBitmapInfo *size) {
    int format = FPDFBitmap_GetFormat(from), width = FPDFBitmap_GetWidth(from), height = FPDFBitmap_GetHeight(from);
    int step = format == FPDFBitmap_Gray ? 1 : format == FPDFBitmap_BGR ? 3 : format == FPDFBitmap_BGRx ? 4 : 0;
    int new_width = (int) size->width, new_height = (int) size->height;
    const unsigned char *data = FPDFBitmap_GetBuffer(from);
    if (!step || !data || width < new_width || height < new_height) return 0;
    float *row = malloc((size_t) new_width * 3 * sizeof(float)), *sum = calloc((size_t) new_width * 3, sizeof(float));
    int ok = row && sum, stride = FPDFBitmap_GetStride(from), green = step > 1 ? 1 : 0, red = step > 1 ? 2 : 0;
    float across = (float) width / (float) new_width, down = (float) height / (float) new_height;
    for (int y = 0, at = 0; ok && y < height && at < new_height; y++) {
        const unsigned char *dot = data + (size_t) y * (size_t) stride;
        for (int i = 0; i < new_width; i++) {
            // The first and the last dot can be in it only in part.
            float left = (float) i * across, right = i == new_width - 1 ? (float) width : left + across;
            float r = 0, g = 0, b = 0, all = 0;
            for (int x = (int) left; x < width && (float) x < right; x++) {
                float part = ((float) x + 1 < right ? (float) x + 1 : right) - ((float) x > left ? (float) x : left);
                const unsigned char *p = dot + x * step;
                r += part * p[red];
                g += part * p[green];
                b += part * p[0];
                all += part;
            }
            row[i * 3] = r / all;
            row[i * 3 + 1] = g / all;
            row[i * 3 + 2] = b / all;
        }
        // The row can end one new row and start the next.
        float top = (float) y, bottom = (float) y + 1;
        while (top < bottom && at < new_height) {
            float end = at == new_height - 1 ? (float) height : (float) (at + 1) * down;
            float part = (end < bottom ? end : bottom) - top;
            if (part > 0) for (int i = 0; i < new_width * 3; i++) sum[i] += part * row[i];
            if (end > bottom) break;
            unsigned char *out = to + (size_t) at * size->stride;
            for (int i = 0; i < new_width; i++, out += 4) {
                for (int c = 0; c < 3; c++) {
                    float value = sum[i * 3 + c] / down + 0.5f;
                    out[c] = (unsigned char) (value > 255 ? 255 : value);
                }
                out[3] = 255;
            }
            memset(sum, 0, (size_t) new_width * 3 * sizeof(float));
            top = end;
            at++;
        }
    }
    free(row);
    free(sum);
    return ok;
}

JNIEXPORT jboolean JNICALL Java_dev_mrwick_pdfium_Pdfium_picture(JNIEnv *env, jobject self, jlong doc, jint index, jint number, jobject bitmap) {
    (void) self;
    AndroidBitmapInfo size;
    void *pixels;
    Wanted wanted = {number, NULL};
    if (AndroidBitmap_getInfo(env, bitmap, &size) || size.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return JNI_FALSE;
    FPDF_PAGE page = fresh_page((Doc *) (intptr_t) doc, index);
    if (!page) return JNI_FALSE;
    walk(page, take_picture, &wanted);
    FPDF_ClosePage(page);
    int ok = wanted.bitmap && !AndroidBitmap_lockPixels(env, bitmap, &pixels);
    if (ok) {
        ok = scale(wanted.bitmap, pixels, &size);
        AndroidBitmap_unlockPixels(env, bitmap);
    }
    if (wanted.bitmap) FPDFBitmap_Destroy(wanted.bitmap);
    return ok ? JNI_TRUE : JNI_FALSE;
}

// The text pieces of a page itself, in the order of the file. A text in a group of objects is not one of them.
static FPDF_PAGEOBJECT *text_pieces(FPDF_PAGE page, int *count) {
    int all = FPDFPage_CountObjects(page);
    FPDF_PAGEOBJECT *pieces = calloc((size_t) (all > 0 ? all : 0) + 1, sizeof(FPDF_PAGEOBJECT));
    *count = 0;
    for (int i = 0; pieces && i < all; i++) {
        FPDF_PAGEOBJECT object = FPDFPage_GetObject(page, i);
        if (object && FPDFPageObj_GetType(object) == FPDF_PAGEOBJ_TEXT) pieces[(*count)++] = object;
    }
    return pieces;
}

enum { PIECE = 13 };

// See Pdfium.kt.
JNIEXPORT jobjectArray JNICALL Java_dev_mrwick_pdfium_Pdfium_pieces(JNIEnv *env, jobject self, jlong doc, jint index) {
    (void) self;
    jobjectArray result = NULL;
    int count = 0, used = 0, font_count = 0, at = 0, space = 0;
    FPDF_PAGE page = fresh_page((Doc *) (intptr_t) doc, index);
    FPDF_TEXTPAGE text = page ? FPDFText_LoadPage(page) : NULL;
    int chars = text ? FPDFText_CountChars(text) : 0;
    FPDF_PAGEOBJECT *pieces = text && chars > 0 ? text_pieces(page, &count) : NULL;
    jdouble *numbers = calloc((size_t) count * PIECE + 1, sizeof(jdouble));
    FPDF_FONT *fonts = calloc((size_t) count + 1, sizeof(FPDF_FONT));
    jint *letters = malloc(sizeof(jint) * ((size_t) (chars > 0 ? chars : 0) * 3 + 1));
    jdouble *places = malloc(sizeof(jdouble) * ((size_t) (chars > 0 ? chars : 0) * 2 + 1));
    if (!pieces || !numbers || !fonts || !letters || !places || !count) goto done;
    // From the space of the page to points from the top left corner, as you see the page.
    const int fine = 1000;
    int x0, y0, x1, y1, x2, y2, width = (int) lroundf(FPDF_GetPageWidthF(page) * (float) fine), height = (int) lroundf(FPDF_GetPageHeightF(page) * (float) fine);
    if (!FPDF_PageToDevice(page, 0, 0, width, height, 0, 0, 0, &x0, &y0) || !FPDF_PageToDevice(page, 0, 0, width, height, 0, fine, 0, &x1, &y1) ||
        !FPDF_PageToDevice(page, 0, 0, width, height, 0, 0, fine, &x2, &y2)) goto done;
    const double unit = (double) fine * fine;
    const double ma = (x1 - x0) / unit, mb = (y1 - y0) / unit, mc = (x2 - x0) / unit, md = (y2 - y0) / unit, me = (double) x0 / fine, mf = (double) y0 / fine;
    for (int i = 0; i < count; i++) {
        FS_MATRIX m;
        float size = 0, up = 0, down = 0;
        unsigned int r = 0, g = 0, b = 0, a = 255;
        FPDF_FONT font = FPDFTextObj_GetFont(pieces[i]);
        if (!font || !FPDFPageObj_GetMatrix(pieces[i], &m) || !FPDFTextObj_GetFontSize(pieces[i], &size)) goto done;
        int number = 0;
        while (number < font_count && fonts[number] != font) number++;
        if (number == font_count) fonts[font_count++] = font;
        FPDFFont_GetAscent(font, size, &up);
        FPDFFont_GetDescent(font, size, &down);
        FPDFPageObj_GetFillColor(pieces[i], &r, &g, &b, &a);
        const jdouble values[PIECE] = {
            m.a * ma + m.b * mc, m.a * mb + m.b * md, m.c * ma + m.d * mc, m.c * mb + m.d * md, m.e * ma + m.f * mc + me, m.e * mb + m.f * md + mf,
            size, number, up, down, FPDFFont_GetFlags(font), (double) (a << 24 | r << 16 | g << 8 | b), FPDFTextObj_GetTextRenderMode(pieces[i])
        };
        memcpy(numbers + i * PIECE, values, sizeof(values));
    }
    for (int i = 0; i < chars; i++) {
        double x, y;
        unsigned int c = FPDFText_GetUnicode(text, i);
        if (FPDFText_IsGenerated(text, i) == 1) { // PDFium puts a space or the end of a line there.
            space = 1;
            continue;
        }
        FPDF_PAGEOBJECT object = FPDFText_GetTextObject(text, i);
        for (int k = 0; k < count && pieces[at] != object; k++) at = (at + 1) % count;
        if (pieces[at] != object || !FPDFText_GetCharOrigin(text, i, &x, &y)) continue;
        letters[used * 3] = (jint) c;
        letters[used * 3 + 1] = at;
        letters[used * 3 + 2] = space;
        places[used * 2] = x * ma + y * mc + me;
        places[used++ * 2 + 1] = x * mb + y * md + mf;
        space = 0;
    }
    jintArray all = (*env)->NewIntArray(env, used * 3);
    jdoubleArray where = all ? (*env)->NewDoubleArray(env, used * 2) : NULL;
    jdoubleArray values = where ? (*env)->NewDoubleArray(env, count * PIECE) : NULL;
    jobjectArray names = values ? (*env)->NewObjectArray(env, font_count, (*env)->FindClass(env, "java/lang/String"), NULL) : NULL;
    if (!names) goto done;
    for (int i = 0; i < font_count; i++) {
        char name[256] = "";
        jchar wide[256];
        FPDFFont_GetBaseFontName(fonts[i], name, sizeof(name));
        int length = 0;
        while (length < 255 && name[length]) wide[length] = (unsigned char) name[length], length++;
        jstring string = (*env)->NewString(env, wide, length);
        if (!string) goto done;
        (*env)->SetObjectArrayElement(env, names, i, string);
        (*env)->DeleteLocalRef(env, string);
    }
    (*env)->SetIntArrayRegion(env, all, 0, used * 3, letters);
    (*env)->SetDoubleArrayRegion(env, where, 0, used * 2, places);
    (*env)->SetDoubleArrayRegion(env, values, 0, count * PIECE, numbers);
    result = (*env)->NewObjectArray(env, 4, (*env)->FindClass(env, "java/lang/Object"), NULL);
    if (!result) goto done;
    (*env)->SetObjectArrayElement(env, result, 0, all);
    (*env)->SetObjectArrayElement(env, result, 1, where);
    (*env)->SetObjectArrayElement(env, result, 2, values);
    (*env)->SetObjectArrayElement(env, result, 3, names);
done:
    free(pieces);
    free(numbers);
    free(fonts);
    free(letters);
    free(places);
    if (text) FPDFText_ClosePage(text);
    if (page) FPDF_ClosePage(page);
    return result;
}

JNIEXPORT jfloatArray JNICALL Java_dev_mrwick_pdfium_Pdfium_widths(JNIEnv *env, jobject self, jlong doc, jint index, jintArray pieces, jintArray letters) {
    (void) self;
    int size = (*env)->GetArrayLength(env, letters), count = 0;
    jfloatArray result = (*env)->NewFloatArray(env, size);
    jint *p = result ? (*env)->GetIntArrayElements(env, pieces, NULL) : NULL;
    jint *c = p ? (*env)->GetIntArrayElements(env, letters, NULL) : NULL;
    jfloat *widths = c ? calloc((size_t) size + 1, sizeof(jfloat)) : NULL;
    FPDF_PAGE page = widths ? fresh_page((Doc *) (intptr_t) doc, index) : NULL;
    FPDF_PAGEOBJECT *all = page ? text_pieces(page, &count) : NULL;
    for (int i = 0; all && i < size; i++) {
        FPDF_FONT font = p[i] >= 0 && p[i] < count ? FPDFTextObj_GetFont(all[p[i]]) : NULL;
        if (font) FPDFFont_GetGlyphWidth(font, (uint32_t) c[i], 1000, &widths[i]);  // The call takes the Unicode, not the glyph.
    }
    if (all) (*env)->SetFloatArrayRegion(env, result, 0, size, widths);
    free(all);
    if (page) FPDF_ClosePage(page);
    free(widths);
    if (c) (*env)->ReleaseIntArrayElements(env, letters, c, JNI_ABORT);
    if (p) (*env)->ReleaseIntArrayElements(env, pieces, p, JNI_ABORT);
    return result;
}
