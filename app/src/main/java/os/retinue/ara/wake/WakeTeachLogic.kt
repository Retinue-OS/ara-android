package os.retinue.ara.wake

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * "Teach wake word": after each wake the shell keeps the audio that woke it
 * for a while, and the user says whether the wake was right, wrong, or not to
 * be used at all. A clip marked right or wrong goes to a wake word generator
 * project as a recording of the phrase or of other talk; one discarded, or
 * left unmarked, is deleted on the phone and never leaves it. This file is
 * the framework-free part (see [WakeClips] for the runtime).
 */
object WakeTeachLogic {

    /** How long the listener keeps the audio it heard: what a clip holds. */
    const val RING_SECONDS = 3

    /** Samples in the ring (16 kHz mono). */
    const val RING_SAMPLES = WakeFeatures.SAMPLE_RATE * RING_SECONDS

    /**
     * What is uploaded: the clip's last 2 s, either way. The wake comes at the
     * end of what triggered it. The generator trains on one 2 s window per
     * phrase clip (its first 2 s), and cuts other talk into 2 s windows from
     * the start, 1.5 s apart: a 3 s clip would give only its first 2 s, and
     * the second that woke the phone would never be learned. All 3 s are kept
     * on the phone, to be heard.
     */
    const val UPLOAD_SAMPLES = WakeFeatures.SAMPLE_RATE * 2

    /** After an upload failed, the clip waits at least this long for another try. */
    const val RETRY_GRACE_MS = 2 * 60 * 1000L

    /**
     * How long a clip waits for the user's answer before it is deleted: the
     * user's choice ([KEEP_CHOICES], hours), a day unless chosen otherwise, so a
     * night's wakes can be gone through in the morning.
     */
    const val DEFAULT_KEEP_HOURS = 24
    val KEEP_CHOICES = listOf(1, 24, 168)

    /** [hours] as a keep time in ms, one of [KEEP_CHOICES] (anything else: the default). */
    fun keepMs(hours: Int): Long = (if (hours in KEEP_CHOICES) hours else DEFAULT_KEEP_HOURS) * 3_600_000L

    /** At most this many clips wait at once; the oldest goes first. */
    const val MAX_PENDING = 50

    /**
     * A wake after which the page's voice conversation never heard speech is
     * likely false. The page reports only that it holds the mic (or a
     * conversation): with no speech it gives it back when its no-speech window
     * closes; with speech it holds on through the take and Ara's answer. So
     * [silentAfter] counts a hold no longer than that window plus
     * [VOICE_MARGIN_MS] as silence: a hint for the list, never a verdict.
     */
    const val VOICE_START_MS = 20_000L
    const val VOICE_MARGIN_MS = 5_000L

    /**
     * A wake the page never took up: no voice conversation began within
     * [UNANSWERED_MS] (the shell's own window for handing a wake on, 60 s),
     * typically at night, phone locked, nobody reaching for it. Marked
     * unanswered, not silent: a real wake nobody could take up looks the same,
     * so it is never answered Wrong in bulk. A voice conversation that begins
     * later still clears the mark.
     */
    const val UNANSWERED_MS = 60_000L

    /** The `setting` the generator stores with each upload, so the clips can be told apart there. */
    const val SETTING = "ara-wake"

    /**
     * A generator project: [base] is the generator's address (its API lives
     * under `<base>/api/`), [project] the project's id.
     */
    data class Target(val base: HttpUrl, val project: String) {
        /** Where a recording of the project is uploaded. */
        val uploadUrl: HttpUrl
            get() = base.newBuilder().addPathSegments("api/projects").addPathSegment(project).addPathSegment("recordings").build()
    }

    private val PROJECT_ID = Regex("^[A-Za-z0-9_-]{1,100}$")

    /**
     * The project the user named by its page's address, as the generator's
     * page shows it (`https://host/#p/<project>`); also `https://host/p/<project>`
     * and `https://host/api/projects/<project>`. https only; null for anything else.
     */
    fun parseTarget(raw: String?): Target? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return null
        val url = s.toHttpUrlOrNull() ?: return null
        if (url.scheme != "https") return null
        val fragment = url.fragment.orEmpty().trim('/')
        val segments = url.pathSegments.filter { it.isNotEmpty() }
        val (baseSegments, project) = when {
            fragment.startsWith("p/") -> segments to fragment.removePrefix("p/").substringBefore('/')
            segments.size >= 2 && segments[segments.size - 2] == "p" -> segments.dropLast(2) to segments.last()
            segments.size >= 3 && segments[segments.size - 3] == "api" && segments[segments.size - 2] == "projects" ->
                segments.dropLast(3) to segments.last()
            else -> return null
        }
        if (!PROJECT_ID.matches(project)) return null
        val base = url.newBuilder().query(null).fragment(null).encodedPath("/").apply {
            baseSegments.forEach { addPathSegment(it) }
        }.build()
        return Target(base, project)
    }

    /** What the user says about a wake. */
    enum class Verdict(val kind: String) {
        /** The phrase was said: a recording of the phrase. */
        Right("positive"),

        /** It was something else: a recording of other talk. */
        Wrong("negative"),
    }

    /** The part of [clip] that is uploaded (see [UPLOAD_SAMPLES]); the same for either verdict. */
    fun uploadSamples(clip: ShortArray): ShortArray =
        if (clip.size > UPLOAD_SAMPLES) clip.copyOfRange(clip.size - UPLOAD_SAMPLES, clip.size) else clip

    /**
     * The audio heard last, as the listener keeps it while "Teach wake word"
     * is on: [write] each read, [snapshot] at a wake. Audio thread only.
     */
    class Ring(size: Int = RING_SAMPLES) {
        private val buf = ShortArray(size)
        private var pos = 0
        private var filled = 0

        fun write(pcm: ShortArray, count: Int = pcm.size) {
            for (k in 0 until count) {
                buf[pos] = pcm[k]
                pos = (pos + 1) % buf.size
            }
            filled = minOf(buf.size, filled + count)
        }

        fun snapshot(): ShortArray = snapshot(buf, pos, filled)
    }

    /** [pcm] as a 16-bit mono WAV file at [sampleRate]. */
    fun wav(pcm: ShortArray, sampleRate: Int = WakeFeatures.SAMPLE_RATE): ByteArray {
        val data = pcm.size * 2
        val b = ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + data).put("WAVE".toByteArray(Charsets.US_ASCII))
        b.put("fmt ".toByteArray(Charsets.US_ASCII)).putInt(16).putShort(1).putShort(1)
            .putInt(sampleRate).putInt(sampleRate * 2).putShort(2).putShort(16)
        b.put("data".toByteArray(Charsets.US_ASCII)).putInt(data)
        pcm.forEach { b.putShort(it) }
        return b.array()
    }

    /** The samples of a file written by [wav]; null when it is not one. */
    fun pcmOf(wav: ByteArray): ShortArray? {
        if (wav.size < 44 || String(wav, 0, 4, Charsets.US_ASCII) != "RIFF" || String(wav, 36, 4, Charsets.US_ASCII) != "data") return null
        val b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        val n = minOf(b.getInt(40), wav.size - 44) / 2
        b.position(44)
        return ShortArray(n) { b.short }
    }

    /**
     * The audio heard last, oldest first: the ring's [filled] samples ending
     * just before [pos] (the next write position).
     */
    fun snapshot(ring: ShortArray, pos: Int, filled: Int): ShortArray {
        val n = filled.coerceIn(0, ring.size)
        val out = ShortArray(n)
        val start = Math.floorMod(pos - n, ring.size)
        val first = minOf(n, ring.size - start)
        System.arraycopy(ring, start, out, 0, first)
        System.arraycopy(ring, 0, out, first, n - first)
        return out
    }

    /**
     * Whether a wake at [wakeAt] was followed by silence: the page held the
     * voice flag from [voiceOn] to [voiceOff] (all ms on one clock), with a
     * no-speech window of [noSpeechMs]. Null when it cannot be told: the page
     * did not take the mic within [VOICE_START_MS] of the wake.
     */
    fun silentAfter(wakeAt: Long, voiceOn: Long, voiceOff: Long, noSpeechMs: Long): Boolean? {
        if (voiceOn < wakeAt || voiceOn - wakeAt > VOICE_START_MS || voiceOff < voiceOn) return null
        val held = voiceOff - voiceOn
        return when {
            held <= noSpeechMs + VOICE_MARGIN_MS -> true
            // Well beyond the window: a take, and Ara's answer.
            held >= 2 * noSpeechMs + 3 * VOICE_MARGIN_MS -> false
            // In between (a slow start, an answer cut short): cannot be told.
            else -> null
        }
    }

    /** The clips still waiting at [now]: not past their [expiresAt], the newest [MAX_PENDING]. */
    fun <C> pending(clips: List<C>, now: Long, expiresAt: (C) -> Long): List<C> =
        clips.filter { now < expiresAt(it) }.takeLast(MAX_PENDING)
}
