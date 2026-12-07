package com.gcloud.icloud

import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class FakeGatewayTest {
    @Test
    fun `root contains folder and known file`() = kotlinx.coroutines.runBlocking {
        val items = FakeDriveGateway().listRoot()
        assertEquals(2, items.size)
        assertEquals("Beispiel", items.first().name)
    }

    @Test
    fun `known file has deterministic content`() = kotlinx.coroutines.runBlocking {
        val output = ByteArrayOutputStream()
        FakeDriveGateway().download("known-file", output)
        assertEquals("Hello gCloud\n", output.toString(Charsets.UTF_8.name()))
        assertEquals(output.size().toLong(), FakeDriveGateway().listRoot().last().size)
    }

    @Test
    fun `unknown file fails`(): Unit = kotlinx.coroutines.runBlocking {
        assertFailsWith<NoSuchElementException> {
            FakeDriveGateway().download("missing", ByteArrayOutputStream())
        }
    }

    @Test
    fun `move preserves identity and resume rejects a changed revision`(): Unit = kotlinx.coroutines.runBlocking {
        val drive = FakeDriveGateway()
        val root = drive.listRoot()
        val folder = root.first()
        val file = root.last()
        val fragment = ByteArrayOutputStream()
        drive.downloadRevision(file, fragment, ByteRange(6, 11)) {}
        assertEquals("gCloud", fragment.toString().trim())
        drive.move(ROOT_ID, file, listOf(ROOT_ID, folder.id))
        val moved = drive.listFolder(folder.id).single()
        assertEquals(file.id, moved.id)
        assertFailsWith<DriveConflict> { drive.downloadRevision(file, fragment, ByteRange(6, 11)) {} }
        drive.trash(folder.id, moved)
        assertEquals(emptyList(), drive.listFolder(folder.id))
    }
}
