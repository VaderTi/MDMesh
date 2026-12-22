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

package com.mdmesh.agent.service

import com.mdmesh.core.users.LocalUserApps
import com.mdmesh.policy.OwnerUser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UserAppInventoryTest {
    @Test fun `verified affiliation reads fresh policy once and confirms any repair`() {
        var ids = setOf("other", "ours")
        var reads = 0
        val writes = mutableListOf<Set<String>>()
        fun verify() = UserAppAccess.ensureAffiliation("ours", { reads++; ids }, {
            writes.add(it)
            ids = it
        })
        assertTrue(verify())
        assertEquals(1, reads)
        assertTrue(writes.isEmpty())
        ids = setOf("other")
        assertTrue(verify())
        assertEquals(3, reads)
        assertEquals(listOf(setOf("other", "ours")), writes)
    }

    @Test fun `an unconfirmed affiliation write never grants access`() {
        assertFalse(UserAppAccess.ensureAffiliation("ours", { emptySet() }, {}))
    }

    @Test fun `affiliation is device specific and never falls back to a public constant`() {
        val key = UserAppAccess.affiliation("first-device")
        assertEquals(key, UserAppAccess.affiliation("first-device"))
        assertNotEquals(key, UserAppAccess.affiliation("second-device"))
        assertFalse(key.contains("first-device"))
        assertThrows(IllegalArgumentException::class.java) { UserAppAccess.affiliation(" ") }
    }

    @Test fun `uid guards distinguish both the app and the calling user`() {
        assertTrue(OwnerUser.isCurrent(10123))
        assertTrue(OwnerUser.sameApp(10123, 1010123))
        assertFalse(OwnerUser.sameApp(10124, 1010123))
        assertFalse(OwnerUser.isCurrent(1010123))
        assertFalse(OwnerUser.sameApp(-1, -1))
    }

    @Test fun `a chunked response appears only once and in full`() {
        val chunks = InventoryChunks()
        val packet = ByteArray(CHUNK_BYTES) { 1 }
        val tail = byteArrayOf(2, 3)
        val total = packet.size + tail.size
        assertNull(chunks.append(total, 0, packet))
        assertArrayEquals(packet + tail, chunks.append(total, packet.size, tail))
    }

    @Test fun `rejects gaps duplicates and oversized payloads before allocation`() {
        val chunks = InventoryChunks()
        val packet = ByteArray(CHUNK_BYTES) { 1 }
        val total = packet.size * 2
        fun rejected(length: Int, offset: Int, bytes: ByteArray = packet) {
            assertThrows(IllegalArgumentException::class.java) { chunks.append(length, offset, bytes) }
        }
        rejected(LocalUserApps.MAX_BYTES + 1, 0)
        rejected(total, packet.size)
        rejected(total, 0, byteArrayOf(1))
        assertNull(chunks.append(total, 0, packet))
        rejected(total, 0)
        rejected(total + 1, packet.size)
    }
}
