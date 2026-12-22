package nl.diments.requestify.core.secrets

import java.util.Base64
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import nl.diments.requestify.core.storage.SaveContext
import nl.diments.requestify.core.storage.deleteTestDir

/** [SecretStore.loadFailed] without DPAPI (the "encryption" here is none), so it is checked on any system. */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalPathApi::class)
class SecretStoreLoadFailedTest {
    /** A folder in the file's place cannot be read, on any system. */
    @Test
    fun itTellsNotReadYetFromNoKey() = runTest {
        val dir = createTempDirectory("requestify-secrets")
        try {
            val file = dir.resolve("secrets.json")
            file.resolve("blocker").createDirectories()
            val saves = SaveContext(backgroundScope, { testScheduler.currentTime }, StandardTestDispatcher(testScheduler))
            fun open() = DpapiSecretStore(file, saves, protect = { it }, unprotect = { it })
            val store = open()
            assertTrue(store.loadFailed.value)
            assertNull(store.get("a"))

            file.deleteRecursively()
            file.writeText("""{"a":"${Base64.getEncoder().encodeToString("1".toByteArray())}"}""")
            val seen = mutableListOf<Pair<Boolean, String?>>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { store.loadFailed.collect { seen += it to store.get("a") } }
            advanceTimeBy(5_001)
            assertEquals(listOf(true to null, false to "1"), seen, "the secrets are there before it says so")

            assertFalse(open().loadFailed.value, "read at start: a missing key is really missing")
        } finally {
            dir.deleteTestDir()
        }
    }
}
