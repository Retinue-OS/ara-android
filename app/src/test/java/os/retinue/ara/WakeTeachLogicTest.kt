package os.retinue.ara

import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test
import os.retinue.ara.wake.WakeTeachLogic
import os.retinue.ara.wake.WakeTeachLogic.Verdict

class WakeTeachLogicTest {

    @Test
    fun theProjectIsReadFromItsPageAddress() {
        val t = WakeTeachLogic.parseTarget(" https://wakeword.example.com/#p/ufwache_ara ")!!
        assertEquals("https://wakeword.example.com/", t.base.toString())
        assertEquals("ufwache_ara", t.project)
        assertEquals("https://wakeword.example.com/api/projects/ufwache_ara/recordings", t.uploadUrl.toString())
        // Under a path, as a path, or as the API's own address.
        assertEquals(
            "https://h.example/gen/api/projects/x-1/recordings",
            WakeTeachLogic.parseTarget("https://h.example/gen/#p/x-1")!!.uploadUrl.toString(),
        )
        assertEquals("p2", WakeTeachLogic.parseTarget("https://h.example/p/p2")!!.project)
        assertEquals("p3", WakeTeachLogic.parseTarget("https://h.example/api/projects/p3")!!.project)
        assertEquals("https://h.example:8443/", WakeTeachLogic.parseTarget("https://h.example:8443/?x=1#p/a")!!.base.toString())
    }

    @Test
    fun anythingElseIsNoProject() {
        for (bad in listOf(
            null, "", "  ", "http://h.example/#p/a", "https://h.example/", "https://h.example/#p/",
            "https://h.example/#p/../x", "https://h.example/#p/a b", "ftp://h.example/#p/a", "not a url",
        )) {
            assertNull(WakeTeachLogic.parseTarget(bad), bad.toString())
        }
    }

    @Test
    fun aWavRoundTrips() {
        val pcm = shortArrayOf(0, 1, -1, Short.MAX_VALUE, Short.MIN_VALUE)
        val wav = WakeTeachLogic.wav(pcm)
        assertEquals(44 + 10, wav.size)
        assertEquals("RIFF", String(wav, 0, 4))
        assertEquals("WAVE", String(wav, 8, 4))
        assertContentEquals(pcm, WakeTeachLogic.pcmOf(wav))
        assertNull(WakeTeachLogic.pcmOf(ByteArray(10)))
    }

    @Test
    fun theRingGivesTheLastSamplesOldestFirst() {
        val ring = shortArrayOf(5, 6, 3, 4) // written 1,2,3,4,5,6: next position 2
        assertContentEquals(shortArrayOf(3, 4, 5, 6), WakeTeachLogic.snapshot(ring, 2, 4))
        // Not yet full: only what was written.
        assertContentEquals(shortArrayOf(1, 2), WakeTeachLogic.snapshot(shortArrayOf(1, 2, 0, 0), 2, 2))
        assertContentEquals(shortArrayOf(), WakeTeachLogic.snapshot(ShortArray(4), 0, 0))
    }

    @Test
    fun aRightClipIsItsLastTwoSecondsAWrongOneAllOfIt() {
        val clip = ShortArray(WakeTeachLogic.RING_SAMPLES) { (it % 100).toShort() }
        val right = WakeTeachLogic.samplesFor(Verdict.Right, clip)
        assertEquals(WakeTeachLogic.POSITIVE_SAMPLES, right.size)
        assertEquals(clip.last(), right.last())
        assertEquals(clip.size, WakeTeachLogic.samplesFor(Verdict.Wrong, clip).size)
        val short = ShortArray(100)
        assertEquals(100, WakeTeachLogic.samplesFor(Verdict.Right, short).size)
        assertEquals("positive", Verdict.Right.kind)
        assertEquals("negative", Verdict.Wrong.kind)
    }

    @Test
    fun clipsWaitTenMinutesAndNoMoreThanTwenty() {
        val keep = WakeTeachLogic.KEEP_MS
        val heard = listOf(0L, 1_000L, keep)
        assertEquals(listOf(1_000L, keep), WakeTeachLogic.pending(heard, keep + 500) { it })
        val many = (1L..25L).toList()
        assertEquals((6L..25L).toList(), WakeTeachLogic.pending(many, 30L) { it })
    }
}
