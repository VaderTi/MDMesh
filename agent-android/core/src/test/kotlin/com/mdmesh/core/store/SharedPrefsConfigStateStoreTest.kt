package com.mdmesh.core.store

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.mdmesh.proto.ConfigApplyPayload
import com.mdmesh.proto.ConfigAppPermissions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/** The persisted store on the real SharedPreferences. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SharedPrefsConfigStateStoreTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val doc = ConfigApplyPayload(revision = "a".repeat(64))

    @Test
    fun `parallel readers share one decoded snapshot per key and a stale mark preserves documents`() {
        val store = SharedPrefsConfigStateStore(context)
        store.save(doc)
        store.delivered = doc.copy(configurationId = 2)
        store.activeAppPermissions = listOf(ConfigAppPermissions("org.example"))
        store.permissionInstalls = PermissionInstallState("123", doc.revision)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val readers = List(16) {
                Callable { listOf(store.load(), store.delivered, store.activeAppPermissions, store.permissionInstalls) }
            }
            val snapshots = pool.invokeAll(readers).map { it.get() }
            store.markStale()
            assertEquals(ConfigStateStore.STALE_REVISION, store.reportedRevision())
            snapshots.forEach {
                assertSame(requireNotNull(it[0]), store.load())
                assertSame(requireNotNull(it[1]), store.delivered)
                assertSame(it[2], store.activeAppPermissions)
                assertSame(requireNotNull(it[3]), store.permissionInstalls)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `a different writer can replace each cached value without changing the revision`() {
        val reader = SharedPrefsConfigStateStore(context)
        val writer = SharedPrefsConfigStateStore(context)
        val rule = ConfigAppPermissions("org.example")
        val installs = PermissionInstallState("123", doc.revision)
        reader.save(doc)
        reader.delivered = doc
        reader.activeAppPermissions = listOf(rule)
        reader.permissionInstalls = installs
        val applied = requireNotNull(reader.load())
        assertEquals(doc, reader.delivered)
        assertEquals(listOf(rule), reader.activeAppPermissions)
        assertEquals(installs, reader.permissionInstalls)

        val updated = doc.copy(configurationId = 42)
        writer.delivered = updated
        assertEquals(updated, reader.delivered)
        assertSame(applied, reader.load())
        writer.save(updated)
        writer.activeAppPermissions = emptyList()
        writer.permissionInstalls = installs.copy(pending = setOf("camera"))
        assertEquals(updated, reader.load())
        assertEquals(emptyList<ConfigAppPermissions>(), reader.activeAppPermissions)
        assertEquals(setOf("camera"), reader.permissionInstalls?.pending)

        writer.clear()
        assertNull(reader.load())
        assertNull(reader.delivered)
        assertNull(reader.permissionInstalls)
        assertEquals(emptyList<ConfigAppPermissions>(), reader.activeAppPermissions)
    }

    @Test
    fun `mutable inputs cannot change stored snapshots and reenrollment releases the old document`() {
        val store = SharedPrefsConfigStateStore(context)
        val policies = mutableMapOf("wifi" to true)
        val rules = mutableListOf(ConfigAppPermissions("org.example"))
        store.save(doc.copy(policies = policies))
        store.activeAppPermissions = rules
        policies.clear()
        rules.clear()
        val saved = requireNotNull(store.load())
        assertEquals(true, saved.policies["wifi"])
        assertEquals("org.example", store.activeAppPermissions.single().packageName)
        store.clear()
        store.save(saved)
        assertNotSame(saved, store.load())
        assertEquals(emptyList<ConfigAppPermissions>(), store.activeAppPermissions)
    }

    /** A process that ends before an `apply()` is written: only a `commit()` is kept. */
    private class OnlyCommitsKept(base: Context) : ContextWrapper(base) {
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
            val real = super.getSharedPreferences(name, mode)
            return object : SharedPreferences by real {
                override fun edit(): SharedPreferences.Editor {
                    val editor = real.edit()
                    return Proxy.newProxyInstance(
                        javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java),
                    ) { proxy, method, args ->
                        if (method.name == "apply") null
                        else method.invoke(editor, *args.orEmpty()).let { if (it === editor) proxy else it }
                    } as SharedPreferences.Editor
                }
            }
        }
    }

    @Test
    fun `pending permission outcomes survive process death and clear with enrollment`() {
        val key = "appPermissions.org.example.android.permission.CAMERA"
        val state = PermissionInstallState(
            "123", doc.revision, mapOf("org.example" to 10L), mapOf(key to "applied"), setOf(key),
        )
        SharedPrefsConfigStateStore(OnlyCommitsKept(context)).permissionInstalls = state
        val restarted = SharedPrefsConfigStateStore(context)
        assertEquals(state, restarted.permissionInstalls)
        restarted.clear()
        assertNull(SharedPrefsConfigStateStore(context).permissionInstalls)
    }

    @Test
    fun `a lost store reports the stale revision until the re-sent document is saved`() {
        val store = SharedPrefsConfigStateStore(context)
        store.delivered = doc
        store.save(doc)
        assertEquals(doc.revision, store.reportedRevision())

        context.getSharedPreferences("mdm_config", Context.MODE_PRIVATE).edit().clear().commit()
        assertEquals(ConfigStateStore.STALE_REVISION, store.reportedRevision())

        store.delivered = doc
        store.save(doc)
        assertEquals(doc.revision, store.reportedRevision())
    }

    @Test
    fun `a saved document that no longer reads reports the stale revision, though its revision key is intact`() {
        val store = SharedPrefsConfigStateStore(context)
        store.delivered = doc
        store.save(doc)
        assertEquals(doc.revision, store.reportedRevision())
        context.getSharedPreferences("mdm_config", Context.MODE_PRIVATE).edit().putString("doc", "{damaged").commit()

        assertEquals(doc.revision, store.revision())
        assertEquals(ConfigStateStore.STALE_REVISION, store.reportedRevision())
        store.save(doc)
        assertEquals(doc.revision, store.reportedRevision())
    }

    @Test
    fun `each stale mark is counted, and the count outlasts the process and a clear`() {
        val store = SharedPrefsConfigStateStore(context)
        store.save(doc)
        store.markStale()
        store.markStale()
        assertEquals(2L, SharedPrefsConfigStateStore(context).staleMarks)

        store.clear()
        assertEquals(2L, store.staleMarks)
    }

    @Test
    fun `a save and a clear survive the process ending right after`() {
        val ending = SharedPrefsConfigStateStore(OnlyCommitsKept(context))
        ending.save(doc)
        assertEquals(doc, SharedPrefsConfigStateStore(context).load())

        SharedPrefsConfigStateStore(OnlyCommitsKept(context)).clear()
        assertNull(SharedPrefsConfigStateStore(context).load())
    }
}
