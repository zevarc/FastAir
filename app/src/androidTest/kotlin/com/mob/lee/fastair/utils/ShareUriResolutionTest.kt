package com.mob.lee.fastair.utils

import android.content.Context
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ShareUriResolutionTest {

    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun sharedFile(dirName: String, name: String, content: String): File {
        val dir = File(context.externalCacheDir, dirName).apply { mkdirs() }
        return File(dir, name).apply { writeText(content) }
    }

    private fun fileProviderUri(file: File) = FileProvider.getUriForFile(
        context,
        "${context.packageName}.FileProvider",
        file
    )

    @Test
    fun providerUriHasNoFilePath() {
        val uri = fileProviderUri(sharedFile("share-source", "provider.txt", "content"))
        assertNull(context.urlToPath(uri))
    }

    @Test
    fun providerUriIsUsedDirectlyAsContentSource() {
        val source = sharedFile("share-source", "provider.txt", "hello share")
        val entry = context.resolveShareEntry(fileProviderUri(source))
        assertNotNull(entry)
        assertTrue(entry!!.path.startsWith("content://"))
        assertEquals("provider.txt", entry.name)
        assertEquals("hello share".length.toLong(), entry.size)
    }

    @Test
    fun repeatedNamesInDifferentDirsKeepDistinctUris() {
        val first = sharedFile("share-source-a", "dup.txt", "first")
        val second = sharedFile("share-source-b", "dup.txt", "second")
        val firstEntry = context.resolveShareEntry(fileProviderUri(first))
        val secondEntry = context.resolveShareEntry(fileProviderUri(second))
        assertNotNull(firstEntry)
        assertNotNull(secondEntry)
        assertTrue(firstEntry!!.path != secondEntry!!.path)
        assertEquals("dup.txt", firstEntry.name)
        assertEquals("dup.txt", secondEntry.name)
    }

    @Test
    fun unresolvableUriYieldsNull() {
        val source = sharedFile("share-source", "gone.txt", "content")
        val uri = fileProviderUri(source)
        source.delete()
        assertNull(context.resolveShareEntry(uri))
    }
}
