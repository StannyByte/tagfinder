package dev.stannybyte.tiledogs

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic fixture only: separate .debug package, never a release grant. */
@RunWith(AndroidJUnit4::class)
class FixtureGrantTest {
    @Test fun seedSyntheticTestCollar() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "dev.stannybyte.tiledogs.debug")
        val vault = SecureCollarStore(context)
        val before = vault.load()
        try { assertTrue("Fixture needs a clean debug package", before.isEmpty()) }
        finally { before.forEach { it.close() } }
        val fake = CollarGrant("0011223344556677", "Test Tracker", null, ByteArray(16) { it.toByte() }, AccountTrackerRole.OWNER)
        vault.mergeAuthorised(listOf(fake))
        val after = vault.load()
        try {
            check(after.size == 1)
            check(after.single().dog.name == "Test Tracker")
        } finally { after.forEach { it.close() } }
    }
}
