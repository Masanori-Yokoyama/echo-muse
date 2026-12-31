package jp.nuits.echomuse.wake

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CustomWakeStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun saveLoadAndDeleteRoundTripsNumericFeaturesWithoutAudioFiles() {
        val dir = tempFolder.newFolder("musegadget")
        val store = CustomWakeStore(dir)
        assertNull(store.load())

        val profile = CustomWakeProfile(
            enabled = true,
            threshold = 0.68f,
            calibratedThreshold = 0.65f,
            templates = listOf(
                listOf(floatArrayOf(0.1f, -0.2f, 0.3f), floatArrayOf(0.4f, 0.5f, -0.6f)),
                listOf(floatArrayOf(-0.1f, 0.2f, -0.3f)),
            ),
        )
        store.save(profile)

        val files = dir.listFiles().orEmpty()
        assertEquals(1, files.size)
        assertEquals(CustomWakeStore.FILE_NAME, files[0].name)
        assertFalse(files.any { it.name.endsWith(".pcm") || it.name.endsWith(".wav") })

        val loaded = store.load()
        assertNotNull(loaded)
        assertEquals(profile.enabled, loaded!!.enabled)
        assertEquals(profile.threshold, loaded.threshold, 1e-4f)
        assertEquals(profile.calibratedThreshold, loaded.calibratedThreshold, 1e-4f)
        assertEquals(2, loaded.templates.size)
        assertArrayEquals(profile.templates[0][0], loaded.templates[0][0], 1e-4f)
        assertArrayEquals(profile.templates[0][1], loaded.templates[0][1], 1e-4f)
        assertArrayEquals(profile.templates[1][0], loaded.templates[1][0], 1e-4f)

        assertTrue(store.delete())
        assertNull(store.load())
        assertEquals(0, dir.listFiles().orEmpty().size)
    }

    @Test
    fun corruptJsonReturnsNullSafely() {
        val dir = tempFolder.newFolder("corrupt")
        val store = CustomWakeStore(dir)
        java.io.File(dir, CustomWakeStore.FILE_NAME).writeText("{not valid json")
        assertNull(store.load())
    }
}
