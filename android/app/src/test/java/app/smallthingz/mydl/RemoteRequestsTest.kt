package app.smallthingz.mydl

import org.junit.Assert.*
import org.junit.Test

class RemoteRequestsTest {
    private val a = "a".repeat(64)
    private val b = "b".repeat(64)
    private val url = "https://example.org/雪?q=1"
    private val data = mutableMapOf<String, ByteArray>()
    private var failWrites = false
    private val box = object : Mailbox {
        override fun read(key: String) = data[key]
        override fun write(key: String, bytes: ByteArray) {
            check(!failWrites)
            data[key] = bytes
        }
    }
    private val phone = RemoteRequests(box, a, listOf(a,b))
    private val pc = RemoteRequests(box, b, listOf(a,b))

    @Test fun exactWireAndOnePendingPerDirection() {
        assertTrue(phone.send(b, url))
        val request = pc.next { false }!!
        assertEquals(a, request.sender)
        assertTrue(request.id.matches(Regex("[0-9a-f]{32}")))
        assertEquals("${request.id}\n$url", data["req.$a.$b"]!!.decodeToString())
        assertTrue(pc.send(a, url))
        data["ack.$b.$a"] = ("${request.id}\n").toByteArray()
        assertFalse(phone.send(b, "https://other.com"))
        pc.decide(request) { true }
        assertEquals(request.id, data["ack.$b.$a"]!!.decodeToString())
        assertNull(pc.next { false })
        assertTrue(phone.send(b, url))
        assertNotEquals(request.id, pc.next { false }!!.id)
    }

    @Test fun failedCommitOrStaleConfirmationCannotAck() {
        phone.send(b, url)
        val request = pc.next { false }!!
        assertThrows(IllegalStateException::class.java) { pc.decide(request) { false } }
        data["req.$a.$b"] = "${request.id}\nhttps://other.com".toByteArray()
        assertThrows(IllegalArgumentException::class.java) { pc.decide(request) { fail(); true } }
        assertNull(data["ack.$b.$a"])
    }

    @Test fun replayAfterLostAckDoesNotRequeue() {
        phone.send(b, url)
        val request = pc.next { false }!!
        val committed = mutableSetOf<Request>()
        failWrites = true
        assertThrows(IllegalStateException::class.java) { pc.decide(request) { committed.add(request) } }
        failWrites = false
        assertNull(pc.next { it in committed })
        assertEquals(request.id, data["ack.$b.$a"]!!.decodeToString())
    }

    @Test fun rejectSelfUnlinkedAndBadLinks() {
        for (target in listOf(a, "c".repeat(64)))
            assertThrows(IllegalArgumentException::class.java) { phone.send(target, url) }
        for (bad in listOf("content://a", "ftp://a", "http://x@y", "https://", "$url\n",
                "$url\u0000", "https://a/" + "雪".repeat(1363)))
            assertFalse(RemoteRequests.valid(bad))
        assertTrue(RemoteRequests.valid("http://a/" + "x".repeat(4087)))
        assertTrue(data.isEmpty())
    }

    @Test fun ignoreMalformedRequestWithoutOverwritingIt() {
        for (bad in listOf(byteArrayOf(0), ByteArray(34) { -1 },
                ("a".repeat(32) + "\n$url\n").toByteArray())) {
            data["req.$a.$b"] = bad
            assertNull(pc.next { false })
            assertThrows(Exception::class.java) { phone.send(b, url) }
            assertSame(bad, data["req.$a.$b"])
        }
    }
}
