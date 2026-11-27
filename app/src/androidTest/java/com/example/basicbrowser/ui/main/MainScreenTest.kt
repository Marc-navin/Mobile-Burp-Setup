package com.example.basicbrowser.ui.main

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** UI tests for [com.example.basicbrowser.ui.main.MainScreen]. */
class MainScreenTest {

  @get:Rule val composeTestRule = createAndroidComposeRule<ComponentActivity>()

  @Before
  fun setup() {
    composeTestRule.setContent { MainScreen(FAKE_DATA) }
  }

  @Test
  fun firstItem_exists() {
    FAKE_DATA.forEach { composeTestRule.onNodeWithText("Hello $it!").assertExists() }
  }

  @Test
  fun testCreateFileChooserIntent_onDevice_singleAndMultiple() {
    val singleParams = object : android.webkit.WebChromeClient.FileChooserParams() {
      override fun getMode(): Int = MODE_OPEN
      override fun getAcceptTypes(): Array<String> = arrayOf(".pdf")
      override fun isCaptureEnabled(): Boolean = false
      override fun getTitle(): CharSequence? = null
      override fun getFilenameHint(): String? = null
      override fun createIntent(): android.content.Intent = android.content.Intent()
    }
    val singleIntent = com.example.basicbrowser.util.FileChooserHelper.createFileChooserIntent(singleParams)
    org.junit.Assert.assertEquals(android.content.Intent.ACTION_GET_CONTENT, singleIntent.action)
    org.junit.Assert.assertTrue(singleIntent.categories?.contains(android.content.Intent.CATEGORY_OPENABLE) == true)
    org.junit.Assert.assertEquals("application/pdf", singleIntent.type)
    org.junit.Assert.assertFalse(singleIntent.getBooleanExtra(android.content.Intent.EXTRA_ALLOW_MULTIPLE, false))

    val multiParams = object : android.webkit.WebChromeClient.FileChooserParams() {
      override fun getMode(): Int = MODE_OPEN_MULTIPLE
      override fun getAcceptTypes(): Array<String> = arrayOf("image/*")
      override fun isCaptureEnabled(): Boolean = false
      override fun getTitle(): CharSequence? = null
      override fun getFilenameHint(): String? = null
      override fun createIntent(): android.content.Intent = android.content.Intent()
    }
    val multiIntent = com.example.basicbrowser.util.FileChooserHelper.createFileChooserIntent(multiParams)
    org.junit.Assert.assertEquals("image/*", multiIntent.type)
    org.junit.Assert.assertTrue(multiIntent.getBooleanExtra(android.content.Intent.EXTRA_ALLOW_MULTIPLE, false))
  }

  @Test
  fun testParseResultUris_onDevice_singleAndMultiple() {
    val testUri1 = android.net.Uri.parse("content://com.example.provider/files/test1.pdf")
    val testUri2 = android.net.Uri.parse("content://com.example.provider/files/test2.png")

    // 1. Single URI
    val singleData = android.content.Intent().apply { data = testUri1 }
    val singleResult = com.example.basicbrowser.util.FileChooserHelper.parseResultUris(android.app.Activity.RESULT_OK, singleData)
    org.junit.Assert.assertNotNull(singleResult)
    org.junit.Assert.assertEquals(1, singleResult!!.size)
    org.junit.Assert.assertEquals(testUri1, singleResult[0])

    // 2. Multiple URIs via ClipData
    val clipData = android.content.ClipData.newUri(composeTestRule.activity.contentResolver, "label", testUri1)
    clipData.addItem(android.content.ClipData.Item(testUri2))
    val multiData = android.content.Intent().apply { this.clipData = clipData }
    val multiResult = com.example.basicbrowser.util.FileChooserHelper.parseResultUris(android.app.Activity.RESULT_OK, multiData)
    org.junit.Assert.assertNotNull(multiResult)
    org.junit.Assert.assertEquals(2, multiResult!!.size)
    org.junit.Assert.assertEquals(testUri1, multiResult[0])
    org.junit.Assert.assertEquals(testUri2, multiResult[1])

    // 3. Canceled
    val canceledResult = com.example.basicbrowser.util.FileChooserHelper.parseResultUris(android.app.Activity.RESULT_CANCELED, null)
    org.junit.Assert.assertNull(canceledResult)
  }
}

private val FAKE_DATA = listOf("Sample1", "Sample2", "Sample3")
