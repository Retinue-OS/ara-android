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
    fun theRingKeepsTheLastThreeSecondsAcrossReads() {
        val ring = WakeTeachLogic.Ring(size = 5)
        ring.write(shortArrayOf(1, 2, 3))
        assertContentEquals(shortArrayOf(1, 2, 3), ring.snapshot())
        // A read of which only the first part counts, as AudioRecord.read reports it.
        ring.write(shortArrayOf(4, 5, 6, 99), count = 3)
        assertContentEquals(shortArrayOf(2, 3, 4, 5, 6), ring.snapshot())
        assertEquals(WakeTeachLogic.RING_SAMPLES, WakeTeachLogic.Ring().apply { write(ShortArray(60_000)) }.snapshot().size)
    }

    /**
     * The generator's own cut (wakeword/audio.py `windows`, pipeline.py): other
     * talk in 2 s windows from the start, 1.5 s apart; a phrase clip's first 2 s.
     */
    private fun generatorWindows(x: ShortArray, rate: Int = 16_000): List<IntRange> {
        val n = 2 * rate
        val h = rate * 3 / 2
        if (x.size <= n) return listOf(x.indices)
        return (0..x.size - n step h).map { it until it + n }
    }

    @Test
    fun whatIsUploadedReachesTrainingWithTheEndThatWokeThePhone() {
        val clip = ShortArray(WakeTeachLogic.RING_SAMPLES) { it.toShort() }
        val sent = WakeTeachLogic.uploadSamples(clip)
        assertEquals(WakeTeachLogic.UPLOAD_SAMPLES, sent.size)
        assertEquals(clip.last(), sent.last())
        // The generator trains on windows that include the clip's last sample.
        val windows = generatorWindows(sent)
        assertEquals(sent.lastIndex, windows.last().last)
        // The whole 3 s would have lost it: its only window ends a second early.
        assertEquals(listOf(0 until 32_000), generatorWindows(clip))
        assertEquals(100, WakeTeachLogic.uploadSamples(ShortArray(100)).size)
        assertEquals("positive", Verdict.Right.kind)
        assertEquals("negative", Verdict.Wrong.kind)
    }

    @Test
    fun clipsWaitUntilTheirTimeAndNoMoreThanFifty() {
        // Expiry times: one past, two still waiting.
        assertEquals(listOf(2_000L, 3_000L), WakeTeachLogic.pending(listOf(1_000L, 2_000L, 3_000L), 1_500L) { it })
        val many = (100L..159L).toList()
        assertEquals((110L..159L).toList(), WakeTeachLogic.pending(many, 30L) { it })
    }

    @Test
    fun theKeepTimeIsOneOfTheChoicesADayByDefault() {
        assertEquals(3_600_000L, WakeTeachLogic.keepMs(1))
        assertEquals(24 * 3_600_000L, WakeTeachLogic.keepMs(24))
        assertEquals(168 * 3_600_000L, WakeTeachLogic.keepMs(168))
        for (bad in listOf(0, 5, -1, 10_000)) assertEquals(24 * 3_600_000L, WakeTeachLogic.keepMs(bad), bad.toString())
    }

    @Test
    fun aWakeIsSilentWhenThePageGaveTheMicBackWithinItsNoSpeechWindow() {
        val wake = 1_000_000L
        val noSpeech = 8_000L
        // The page took the mic 2 s after the wake and gave it back when its window closed
        // (with some of its own start-up, a thread to load, the chime, inside the margin).
        assertEquals(true, WakeTeachLogic.silentAfter(wake, wake + 2_000, wake + 2_000 + noSpeech + 4_000, noSpeech))
        // It held on through a take and Ara's answer: speech followed.
        assertEquals(false, WakeTeachLogic.silentAfter(wake, wake + 2_000, wake + 40_000, noSpeech))
        // In between: a slow start or an answer cut short cannot be told apart.
        assertNull(WakeTeachLogic.silentAfter(wake, wake + 2_000, wake + 2_000 + noSpeech + 10_000, noSpeech))
        // A longer window (the user's setting) counts too.
        assertEquals(true, WakeTeachLogic.silentAfter(wake, wake, wake + 20_000, 20_000))
        // The page took the mic long after the wake, or before it: unknown.
        assertNull(WakeTeachLogic.silentAfter(wake, wake + 60_000, wake + 61_000, noSpeech))
        assertNull(WakeTeachLogic.silentAfter(wake, wake - 1, wake + 5_000, noSpeech))
    }
}
