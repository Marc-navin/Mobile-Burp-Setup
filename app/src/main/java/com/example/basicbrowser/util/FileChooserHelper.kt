package com.example.basicbrowser.util

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import android.webkit.WebChromeClient

/**
 * Utility helper for handling native Android file picker intents and results
 * for WebView's [WebChromeClient.onShowFileChooser] callback.
 *
 * Supports Storage Access Framework (SAF), MIME type resolution (including file extensions),
 * single and multiple file selection, and safe callback lifecycle management.
 */
object FileChooserHelper {

    /**
     * Resolves HTML `accept` attribute values into valid Android MIME types.
     *
     * Handles:
     * - Standard MIME types (e.g., images, pdfs, plain text)
     * - File extensions: .pdf -> application/pdf, .png -> image/png
     * - Comma-separated lists
     * - Empty/missing values
     */
    fun resolveMimeTypes(
        acceptTypes: Array<String>?,
        mimeTypeResolver: ((String) -> String?)? = null
    ): Array<String> {
        if (acceptTypes == null || acceptTypes.isEmpty()) {
            return arrayOf("*/*")
        }
        val list = mutableListOf<String>()
        for (raw in acceptTypes) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            val parts = trimmed.split(",")
            for (part in parts) {
                val item = part.trim()
                if (item.isEmpty()) continue
                if (item.startsWith(".")) {
                    val ext = item.removePrefix(".").lowercase()
                    val mime = mimeTypeResolver?.invoke(ext) ?: run {
                        try {
                            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                        } catch (_: Throwable) {
                            null
                        }
                    }
                    if (mime != null) {
                        list.add(mime)
                    } else {
                        val fallback = when (ext) {
                            "pdf" -> "application/pdf"
                            "png" -> "image/png"
                            "jpg", "jpeg" -> "image/jpeg"
                            "gif" -> "image/gif"
                            "txt" -> "text/plain"
                            "json" -> "application/json"
                            "html", "htm" -> "text/html"
                            "zip" -> "application/zip"
                            else -> "*/*"
                        }
                        list.add(fallback)
                    }
                } else if (item.contains("/")) {
                    list.add(item)
                } else {
                    val mime = mimeTypeResolver?.invoke(item.lowercase()) ?: run {
                        try {
                            MimeTypeMap.getSingleton().getMimeTypeFromExtension(item.lowercase())
                        } catch (_: Throwable) {
                            null
                        }
                    }
                    if (mime != null) {
                        list.add(mime)
                    } else {
                        list.add(item)
                    }
                }
            }
        }
        return if (list.isEmpty()) arrayOf("*/*") else list.distinct().toTypedArray()
    }

    /**
     * Constructs an [Intent] for [Intent.ACTION_GET_CONTENT] configured according to
     * the requested [WebChromeClient.FileChooserParams].
     */
    fun createFileChooserIntent(
        params: WebChromeClient.FileChooserParams?,
        mimeTypeResolver: ((String) -> String?)? = null
    ): Intent {
        val isMultiple = params?.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
        val acceptTypes = params?.acceptTypes
        val resolvedMimes = resolveMimeTypes(acceptTypes, mimeTypeResolver)

        return Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            if (isMultiple) {
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
            if (resolvedMimes.size == 1) {
                type = resolvedMimes[0]
            } else {
                type = "*/*"
                putExtra(Intent.EXTRA_MIME_TYPES, resolvedMimes)
            }
        }
    }

    /**
     * Parses the result [Intent] from an Activity result into an array of [Uri]s for WebView.
     *
     * Returns `null` if the user cancelled or no files were selected.
     */
    fun parseResultUris(resultCode: Int, data: Intent?): Array<Uri>? {
        if (resultCode != Activity.RESULT_OK || data == null) {
            return null
        }
        val parsed = try {
            WebChromeClient.FileChooserParams.parseResult(resultCode, data)
        } catch (_: Throwable) {
            null
        }
        if (parsed != null && parsed.isNotEmpty()) {
            return parsed
        }
        val clipData = data.clipData
        if (clipData != null && clipData.itemCount > 0) {
            val list = mutableListOf<Uri>()
            for (i in 0 until clipData.itemCount) {
                clipData.getItemAt(i)?.uri?.let { list.add(it) }
            }
            if (list.isNotEmpty()) return list.toTypedArray()
        }
        return data.data?.let { arrayOf(it) }
    }
}
