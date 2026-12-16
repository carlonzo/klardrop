package com.carlom.klardrop.common

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReceivedDownloadsTest {

  @Test
  fun relativePathIsPublicDownloadsKlardrop() {
    assertEquals("klardrop", ReceivedDownloads.FOLDER)
    assertEquals("Download/klardrop/", ReceivedDownloads.RELATIVE_PATH)
    assertTrue(ReceivedDownloads.RELATIVE_PATH.startsWith("Download/klardrop"))
    assertFalse(ReceivedDownloads.RELATIVE_PATH.contains("Pictures"))
    assertFalse(ReceivedDownloads.RELATIVE_PATH.contains("Movies"))
  }

  @Test
  fun legacyDirectoryIsDownloadsKlardrop() {
    val dir = ReceivedDownloads.legacyDirectory(File("/storage/emulated/0/Download"))
    assertEquals("klardrop", dir.name)
    assertEquals("Download", dir.parentFile?.name)
    assertEquals("/storage/emulated/0/Download/klardrop", dir.path)
  }

  @Test
  fun allocateDisplayNameAvoidsCollisions() {
    assertEquals("notes.txt", ReceivedDownloads.allocateDisplayName("notes.txt", emptySet()))
    assertEquals(
      "notes-1.txt",
      ReceivedDownloads.allocateDisplayName("notes.txt", setOf("notes.txt")),
    )
    assertEquals(
      "notes-2.txt",
      ReceivedDownloads.allocateDisplayName("notes.txt", setOf("notes.txt", "notes-1.txt")),
    )
    assertEquals("README-1", ReceivedDownloads.allocateDisplayName("README", setOf("README")))
  }

  @Test
  fun allocateDisplayNameStripsTraversal() {
    assertEquals("secret.txt", ReceivedDownloads.allocateDisplayName("../../secret.txt", emptySet()))
    assertEquals("file", ReceivedDownloads.allocateDisplayName("..", emptySet()))
  }
}
