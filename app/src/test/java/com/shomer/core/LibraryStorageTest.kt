package com.shomer.core

import com.shomer.core.camera.Storage
import com.shomer.core.web.Library
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LibraryStorageTest {
    @Test fun locationFollowsStorageRoots() {
        assertEquals("internal", Storage.location("/sdcard/Shomer/rec/2026-12-21/101500_p.mp4"))
        assertEquals("internal", Storage.location("/storage/emulated/0/Shomer/events/a.mp4"))
        assertEquals("internal", Storage.location("/data/local/tmp/shomer/rec/x.mp4"))
        assertEquals("sd", Storage.location("/storage/9C33-6BBD/Shomer/rec/2026-12-21/101500.mp4"))
        assertEquals("sd", Storage.location("/storage/ABCD-1234/Shomer/events/2026-12-21_101500_p.jpg"))
    }

    @Test fun libraryTagsInternalRootAsInternal() {
        val root = newRoot("internal")
        writeClip(root, "rec/2026-12-21/101500_p.mp4")
        writeClip(root, "events/2026-12-21_101500_p.mp4")
        writePhoto(root, "photos/snap.jpg")
        val json = Library(root).list()
        assertEquals("internal", clip(json.getJSONArray("days").getJSONObject(0).getJSONArray("clips"), 0).getString("storage"))
        assertEquals("internal", clip(json.getJSONArray("events"), 0).getString("storage"))
        assertEquals("internal", clip(json.getJSONArray("photos"), 0).getString("storage"))
        val listed = File(root, "rec/2026-12-21/101500_p.mp4")
        assertEquals(Storage.location(listed.absolutePath), clip(json.getJSONArray("days").getJSONObject(0).getJSONArray("clips"), 0).getString("storage"))
        root.deleteRecursively()
    }

    @Test fun keptClipIsStillFoundByItsOldId() {
        val root = newRoot("keep")
        writeClip(root, "rec/2026-12-28/001302.mp4")
        val lib = Library(root)
        assertTrue(lib.keep("rec/2026-12-28/001302.mp4"))
        assertEquals("2026-12-28_001302.mp4", lib.playable("rec/2026-12-28/001302.mp4")!!.name)
        assertEquals(null, lib.file("rec/2026-12-28/001302.mp4"))
        assertEquals("saved/2026-12-28_001302.mp4", Library.keptId("rec/2026-12-28/001302.mp4"))
        root.deleteRecursively()
    }

    @Test fun aDayWithoutFilesIsNotListed() {
        val root = newRoot("empty")
        java.io.File(root, "rec/2026-12-30").mkdirs()
        writeClip(root, "rec/2026-12-23/101500.mp4")
        val days = Library(root).list().getJSONArray("days")
        assertEquals(1, days.length())
        assertEquals("2026-12-23", days.getJSONObject(0).getString("day"))
        root.deleteRecursively()
    }

    @Test fun keptClipWithACopyIsOneRowAndDeletesBoth() {
        val a = newRoot("in"); val b = newRoot("card")
        val id = "saved/2026-12-28_001302.mp4"
        writeClip(a, id); writeClip(b, id)
        val lib = Library(listOf(a, b))
        assertEquals(1, lib.list().getJSONArray("saved").length())
        assertTrue(lib.delete(id))
        assertEquals(0, lib.list().getJSONArray("saved").length())
        a.deleteRecursively(); b.deleteRecursively()
    }

    @Test fun libraryTagsSdRootAsSd() {
        val root = sdRoot()
        if (root == null) {
            // CI often cannot write /storage/UUID; the list path still uses Storage.location.
            assertEquals("sd", Storage.location("/storage/9C33-6BBD/Shomer/rec/2026-12-21/101500.mp4"))
            assertEquals("sd", Storage.location("/storage/9C33-6BBD/Shomer/events/2026-12-21_111500_p.mp4"))
            assertEquals("sd", Storage.location("/storage/9C33-6BBD/Shomer/saved/keep.jpg"))
            return
        }
        writeClip(root, "rec/2026-12-21/101500.mp4")
        writeClip(root, "events/2026-12-21_111500_p.mp4")
        writePhoto(root, "saved/keep.jpg")
        val json = Library(root).list()
        assertEquals("sd", clip(json.getJSONArray("days").getJSONObject(0).getJSONArray("clips"), 0).getString("storage"))
        assertEquals("sd", clip(json.getJSONArray("events"), 0).getString("storage"))
        assertEquals("sd", clip(json.getJSONArray("photos"), 0).getString("storage"))
        root.deleteRecursively()
    }

    @Test fun mergedLibraryKeepsEachFileOnItsOwnRoot() {
        val internal = newRoot("parked")
        writeClip(internal, "events/2026-12-21_120000_p.mp4")
        val sd = sdRoot()
        if (sd != null) {
            writeClip(sd, "rec/2026-12-21/130000.mp4")
            val json = Library(listOf(internal, sd)).list()
            assertEquals("internal", clip(json.getJSONArray("events"), 0).getString("storage"))
            assertEquals("sd", clip(json.getJSONArray("days").getJSONObject(0).getJSONArray("clips"), 0).getString("storage"))
            sd.deleteRecursively()
        } else {
            val json = Library(listOf(internal)).list()
            assertEquals("internal", clip(json.getJSONArray("events"), 0).getString("storage"))
        }
        internal.deleteRecursively()
    }

    private fun clip(arr: JSONArray, i: Int): JSONObject = arr.getJSONObject(i)

    private fun newRoot(tag: String): File =
        File(System.getProperty("java.io.tmpdir"), "shomer-lib-$tag-${System.nanoTime()}").apply { mkdirs() }

    /** Removable-card path shape used on the car. Null when this JVM cannot write /storage/UUID. */
    private fun sdRoot(): File? {
        val dir = File("/storage/9C33-6BBD/Shomer-test-${System.nanoTime()}")
        return dir.takeIf { it.mkdirs() && it.canWrite() }
    }

    private fun writeClip(root: File, rel: String) {
        val f = File(root, rel)
        f.parentFile?.mkdirs()
        f.writeText("mp4")
        File(f.path.removeSuffix(".mp4") + ".jsonl").writeText("{}\n")
    }

    private fun writePhoto(root: File, rel: String) {
        val f = File(root, rel)
        f.parentFile?.mkdirs()
        f.writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()))
    }
}
