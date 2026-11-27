package com.example.basicbrowser.util

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.webkit.WebChromeClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileChooserHelperTest {

    private fun createMockParams(
        modeVal: Int = WebChromeClient.FileChooserParams.MODE_OPEN,
        acceptTypesVal: Array<String> = emptyArray()
    ): WebChromeClient.FileChooserParams {
        return object : WebChromeClient.FileChooserParams() {
            override fun getMode(): Int = modeVal
            override fun getAcceptTypes(): Array<String> = acceptTypesVal
            override fun isCaptureEnabled(): Boolean = false
            override fun getTitle(): CharSequence? = null
            override fun getFilenameHint(): String? = null
            override fun createIntent(): Intent = Intent()
        }
    }

    // =========================================================================
    // 1. MIME Type Resolution Tests
    // =========================================================================

    @Test
    fun testResolveMimeTypes_nullOrEmpty_returnsWildcard() {
        val resultNull = FileChooserHelper.resolveMimeTypes(null)
        assertArrayEquals(arrayOf("*/*"), resultNull)

        val resultEmpty = FileChooserHelper.resolveMimeTypes(emptyArray())
        assertArrayEquals(arrayOf("*/*"), resultEmpty)

        val resultBlank = FileChooserHelper.resolveMimeTypes(arrayOf("  ", ""))
        assertArrayEquals(arrayOf("*/*"), resultBlank)
    }

    @Test
    fun testResolveMimeTypes_standardMimeType_returnsExactMime() {
        val resultImage = FileChooserHelper.resolveMimeTypes(arrayOf("image/*"))
        assertArrayEquals(arrayOf("image/*"), resultImage)

        val resultAudio = FileChooserHelper.resolveMimeTypes(arrayOf("audio/mpeg"))
        assertArrayEquals(arrayOf("audio/mpeg"), resultAudio)
    }

    @Test
    fun testResolveMimeTypes_fileExtensions_resolvesCorrectly() {
        // .pdf extension mapping
        val resultPdf = FileChooserHelper.resolveMimeTypes(arrayOf(".pdf"))
        assertArrayEquals(arrayOf("application/pdf"), resultPdf)

        // .png extension mapping
        val resultPng = FileChooserHelper.resolveMimeTypes(arrayOf(".png"))
        assertArrayEquals(arrayOf("image/png"), resultPng)

        // Multiple extensions
        val resultMultiple = FileChooserHelper.resolveMimeTypes(arrayOf(".jpg, .jpeg, .png"))
        assertTrue(resultMultiple.contains("image/jpeg"))
        assertTrue(resultMultiple.contains("image/png"))
    }

    @Test
    fun testResolveMimeTypes_mixedMimeAndExtensions() {
        val result = FileChooserHelper.resolveMimeTypes(arrayOf("image/*, .pdf, text/plain"))
        assertTrue(result.contains("image/*"))
        assertTrue(result.contains("application/pdf"))
        assertTrue(result.contains("text/plain"))
        assertEquals(3, result.size)
    }

    @Test
    fun testResolveMimeTypes_customResolver() {
        val customResolver: (String) -> String? = { ext ->
            if (ext == "custom") "application/x-custom" else null
        }
        val result = FileChooserHelper.resolveMimeTypes(arrayOf(".custom"), customResolver)
        assertArrayEquals(arrayOf("application/x-custom"), result)
    }
}
