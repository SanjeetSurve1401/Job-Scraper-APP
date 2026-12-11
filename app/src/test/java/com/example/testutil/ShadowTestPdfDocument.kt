package com.example.testutil

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.pdf.PdfDocument
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers
import java.io.OutputStream

/**
 * Lightweight Robolectric test shadow for [PdfDocument] on SDK 36 where the native
 * constructor leaves `mNativeDocument == 0`, causing `startPage()` to throw
 * `IllegalStateException: document is closed!` in headless JVM tests.
 */
@Implements(PdfDocument::class)
class ShadowTestPdfDocument {

    private var closed = false
    private val finishedPages = mutableListOf<PdfDocument.PageInfo>()
    private var currentPage: PdfDocument.Page? = null

    @Implementation
    fun __constructor__() {
        closed = false
        finishedPages.clear()
        currentPage = null
    }

    @Implementation
    fun startPage(pageInfo: PdfDocument.PageInfo?): PdfDocument.Page {
        check(!closed) { "document is closed!" }
        requireNotNull(pageInfo) { "pageInfo cannot be null" }
        check(currentPage == null) { "current page not finished" }
        val width = pageInfo.pageWidth.coerceAtLeast(1)
        val height = pageInfo.pageHeight.coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val page = ReflectionHelpers.callConstructor(
            PdfDocument.Page::class.java,
            ReflectionHelpers.ClassParameter.from(Canvas::class.java, canvas),
            ReflectionHelpers.ClassParameter.from(PdfDocument.PageInfo::class.java, pageInfo)
        )
        currentPage = page
        return page
    }

    @Implementation
    fun finishPage(page: PdfDocument.Page?) {
        check(!closed) { "document is closed!" }
        requireNotNull(page) { "page cannot be null" }
        check(page === currentPage) { "invalid page" }
        finishedPages.add(page.info)
        currentPage = null
    }

    @Implementation
    fun writeTo(out: OutputStream) {
        check(!closed) { "document is closed!" }
        check(currentPage == null) { "cannot write while a page is open" }
        val payload = "%PDF-1.4\n% Robolectric ShadowTestPdfDocument pages=${finishedPages.size}\n%%EOF\n"
        out.write(payload.toByteArray(Charsets.US_ASCII))
        out.flush()
    }

    @Implementation
    fun getPages(): List<PdfDocument.PageInfo> = finishedPages.toList()

    @Implementation
    fun close() {
        closed = true
        currentPage = null
    }
}
