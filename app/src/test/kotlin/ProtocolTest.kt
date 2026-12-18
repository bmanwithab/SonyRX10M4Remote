package io.howardtechworks.rx10

import org.junit.Assert.*
import org.junit.Test
import java.io.*

class ProtocolTest {
    private val ip = "192.168.122.1"
    private val xml = """<root xmlns:x="urn:sony"><modelName>DSC-RX10M4</modelName>
        <x:X_ScalarWebAPI_Service>
        <x:X_ScalarWebAPI_ServiceType>camera</x:X_ScalarWebAPI_ServiceType>
        <x:X_ScalarWebAPI_ActionList_URL>http://$ip:10000/sony/</x:X_ScalarWebAPI_ActionList_URL>
        </x:X_ScalarWebAPI_Service></root>"""

    @Test fun discoversM4() = assertEquals("http://$ip:10000/sony/camera",endpoint(ip,xml))
    @Test fun rejectsM3() { assertThrows(IllegalArgumentException::class.java) { endpoint(ip,xml.replace("M4","M3")) } }
    @Test fun checksDestination() {
        for (host in listOf("example.com","$ip@external.org","127.0.0.1","other@$ip")) {
            assertThrows(IllegalArgumentException::class.java) { cameraUrl(ip,"http://$host/file.jpg") }
        }
    }
    private fun packet(type: Int) = byteArrayOf(-1,type.toByte()) + ByteArray(6) +
        byteArrayOf(0x24,0x35,0x68,0x79,0,0,3,1) + ByteArray(120) + byteArrayOf(1,2,3,0)
    @Test fun skipsMetadataAndPadding() {
        val stream = DataInputStream((packet(2)+packet(1)+packet(1)).inputStream())
        repeat(2) { assertArrayEquals(byteArrayOf(1,2,3),stream.frame()) }
    }
    @Test fun rejectsTruncation() {
        assertThrows(EOFException::class.java) { DataInputStream(packet(1).copyOf(137).inputStream()).frame() }
    }
    @Test fun ignoresOldShotsAndDuplicateEvents() {
        val shots = ShotTracker()
        assertNull(shots.changed("old.jpg"))
        assertNull(shots.changed(null))
        assertNull(shots.changed("old.jpg"))
        assertEquals("new.jpg",shots.changed("new.jpg"))
        assertNull(shots.changed("new.jpg"))
        shots.mark("phone.jpg")
        assertNull(shots.changed("phone.jpg"))
    }
    @Test fun acceptsFirstShotAfterEmptyBaseline() {
        val shots = ShotTracker()
        shots.mark(null)
        assertEquals("one.jpg",shots.changed("one.jpg"))
    }

    @Test fun waitsForLockAndReleases() {
        val trace = mutableListOf<String>()
        val states = listOf("Not Focusing","Focusing","Focused").iterator()
        focusedShot({trace.add("down")},{states.next().also {trace.add(it)}},{trace.add("up")},{trace.add("shot")})
        assertEquals(listOf("down","Not Focusing","Focusing","Focused","shot","up"),trace)
    }
    @Test fun noExposureOnFailureOrTimeout() {
        for (state in listOf("Failed","Not Focusing",null)) {
            var released = false
            assertThrows(IOException::class.java) {
                focusedShot({},{state},{released=true},{fail("unfocused shutter")})
            }
            assertTrue(released)
        }
    }
    @Test fun reviewPagingStopsAtEnds() {
        assertEquals(1, pageTarget(0,1,3))
        assertEquals(0, pageTarget(1,-1,3))
        assertNull(pageTarget(0,-1,3))
        assertNull(pageTarget(2,1,3))
        assertNull(pageTarget(0,1,1))
        assertNull(pageTarget(0,-1,1))
        assertNull(pageTarget(-1,1,3))
        assertNull(pageTarget(0,1,0))
    }

    @Test fun gpsDmsFormatsExifRationals() {
        assertEquals("33/1,13/1,509304/10000", gpsDms(33.230814))
        assertEquals("84/1,52/1,225479/10000", gpsDms(-84.87293))
        assertEquals("0/1,0/1,0/10000", gpsDms(0.0))
        assertEquals("180/1,0/1,0/10000", gpsDms(-180.0))
    }

    @Test fun lostResponseDoesNotReplay() {
        var count=0
        var released=false
        assertThrows(IOException::class.java) {
            focusedShot({},{"Focused"},{released=true},{count++; throw IOException()})
        }
        assertEquals(1,count)
        assertTrue(released)
    }
}
