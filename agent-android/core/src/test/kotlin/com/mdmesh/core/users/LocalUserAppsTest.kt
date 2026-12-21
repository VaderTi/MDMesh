/*
 * Copyright (C) 2026 the MDMesh contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.mdmesh.core.users

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalUserAppsTest {
    private fun app(pkg: String, flags: Int = 0) = PackageInfo().apply {
        packageName = pkg
        applicationInfo = ApplicationInfo().also { it.flags = flags }
        versionName = "1.2"
        longVersionCode = 12
    }

    @Test fun `filters both kinds of system apps without requiring a launcher or excluding the agent`() {
        val packages = listOf(
            app("org.example.service"),
            app("com.mdmesh.agent"),
            app("android", ApplicationInfo.FLAG_SYSTEM),
            app("com.example.upgraded", ApplicationInfo.FLAG_UPDATED_SYSTEM_APP),
        )
        var labels = 0
        val report = LocalUserApps.collect(packages) { labels++; "Label" }
        assertEquals(2, labels)
        assertEquals(listOf("com.mdmesh.agent", "org.example.service"), report.apps.map { it.pkg })
        assertTrue(LocalUserApps.collect(packages.drop(2)) { error("unused") }.apps.isEmpty())
    }

    @Test fun `caps UTF16 safely and degrades bad labels and invalid versions`() {
        val entry = app("org.example.service").apply {
            versionName = "\n" + "V".repeat(150)
            longVersionCode = Long.MAX_VALUE
        }
        val row = LocalUserApps.collect(listOf(entry)) { "\t" + "月".repeat(159) + "📌" }.apps.single()
        assertEquals("月".repeat(159), row.label)
        assertEquals("V".repeat(128), row.versionName)
        assertNull(row.versionCode)
        assertEquals(entry.packageName, LocalUserApps.collect(listOf(entry)) { error("missing") }.apps.single().label)
    }

    @Test fun `refuses duplicate corrupt and excessive entries instead of emitting a partial scan`() {
        val valid = app("org.example.valid")
        listOf(
            listOf(valid, valid),
            listOf(valid, app("bad id")),
            listOf(valid, app("org.example.missing").apply { applicationInfo = null }),
            List(1025) { app("org.example.pkg$it") },
        ).forEach { packages ->
            assertThrows(IllegalStateException::class.java) { LocalUserApps.collect(packages) { "Title" } }
        }
    }
}
