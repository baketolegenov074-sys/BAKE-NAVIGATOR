package kz.bake.navigator

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.ToneGenerator
import android.media.MediaPlayer
import android.speech.tts.TextToSpeech
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

class NavigationVoiceHelper(private val context: Context) : TextToSpeech.OnInitListener {
    private var engine: TextToSpeech? = TextToSpeech(context.applicationContext, this)
    private var ready = false
    private var language = Locale("ru", "RU")
    private var selectedLanguage = "ru"
    private var player: MediaPlayer? = null
    private var playingFile: File? = null
    private var clickTone: ToneGenerator? = null

    override fun onInit(status: Int) {
        ready = status == TextToSpeech.SUCCESS
        if (ready) engine?.language = language
    }

    fun setLanguage(languageCode: String): Boolean {
        if (languageCode.startsWith("kk", true)) {
            selectedLanguage = "kk"
            return true
        }
        val requested = Locale("ru", "RU")
        val tts = engine ?: return false
        if (!ready || tts.isLanguageAvailable(requested) < TextToSpeech.LANG_AVAILABLE) return false
        language = requested
        selectedLanguage = "ru"
        return tts.setLanguage(language) >= TextToSpeech.LANG_AVAILABLE
    }

    fun playButtonClick() {
        try {
            if (clickTone == null) clickTone = ToneGenerator(AudioManager.STREAM_MUSIC, 65)
            clickTone?.startTone(ToneGenerator.TONE_PROP_BEEP, 90)
        } catch (_: Exception) { }
    }

    fun speakClip(id: Int) {
        if (selectedLanguage == "kk") playClipIds(listOf(id))
    }

    fun speakEvent(kazakhClipId: Int, russianText: String) {
        if (selectedLanguage == "kk") playClipIds(listOf(kazakhClipId))
        else speak(russianText)
    }

    fun speak(text: String) {
        if (text.isBlank()) return
        if (selectedLanguage == "kk") {
            if (text.contains("Назар аударыңыз", true)) playClipIds(listOf(55))
            else if (ready) engine?.speak(text, TextToSpeech.QUEUE_ADD, null, "bake-navigation-fallback")
        } else if (ready) {
            engine?.speak(text, TextToSpeech.QUEUE_ADD, null, "bake-navigation")
        }
    }

    fun speakNavigationStep(instruction: String, distanceMeters: Int) {
        if (selectedLanguage != "kk") {
            speak(instruction)
            return
        }
        val lower = instruction.lowercase(Locale.ROOT)
        val suffix = when {
            lower.contains("оңға") -> 149
            lower.contains("солға") -> 150
            lower.contains("тура") -> 151
            else -> null
        }
        if (distanceMeters > 0 && suffix != null) {
            playClipIds(numberClipIds(distanceMeters.coerceIn(0, 10000)) + suffix)
            return
        }
        val staticId = when {
            lower.contains("кері") -> 15
            lower.contains("оңға") -> 9
            lower.contains("солға") -> 10
            lower.contains("тура") -> 8
            lower.contains("айналма") && lower.contains("екінші") -> 22
            lower.contains("айналма") -> 21
            lower.contains("оң жақтағы жолға") -> 13
            lower.contains("сол жақтағы жолға") -> 14
            lower.contains("келесі көшеге") && lower.contains("оңға") -> 32
            lower.contains("келесі көшеге") && lower.contains("солға") -> 33
            else -> null
        }
        if (staticId != null) playClipIds(listOf(staticId))
        else if (ready) engine?.speak(instruction, TextToSpeech.QUEUE_ADD, null, "bake-navigation-kz-fallback")
    }

    fun speakSpeedLimit(limitKmh: Int) {
        if (selectedLanguage == "kk") {
            playClipIds(listOf(152) + numberClipIds(limitKmh.coerceIn(0, 10000)) + 153)
        } else {
            speak("Внимание. Ограничение скорости $limitKmh километров в час")
        }
    }

    private fun numberClipIds(value: Int): List<Int> {
        val ids = mutableListOf<Int>()
        var n = value
        if (n == 0) return listOf(107)
        val exact = mapOf(1000 to 144, 2000 to 145, 3000 to 146, 5000 to 147, 10000 to 148)
        if (exact.containsKey(n)) return listOf(exact.getValue(n))
        if (n >= 1000) {
            val thousands = (n / 1000) * 1000
            exact[thousands]?.let(ids::add)
            n %= 1000
        }
        val hundreds = mapOf(100 to 135, 200 to 136, 300 to 137, 400 to 138, 500 to 139, 600 to 140, 700 to 141, 800 to 142, 900 to 143)
        val h = (n / 100) * 100
        if (h > 0) ids.add(hundreds.getValue(h))
        n %= 100
        val small = mapOf(
            1 to 108, 2 to 109, 3 to 110, 4 to 111, 5 to 112, 6 to 113, 7 to 114, 8 to 115, 9 to 116,
            10 to 117, 11 to 118, 12 to 119, 13 to 120, 14 to 121, 15 to 122, 16 to 123, 17 to 124, 18 to 125, 19 to 126,
            20 to 127, 30 to 128, 40 to 129, 50 to 130, 60 to 131, 70 to 132, 80 to 133, 90 to 134
        )
        if (n > 0) {
            small[n]?.let(ids::add) ?: run {
                val tens = (n / 10) * 10
                if (tens > 0) ids.add(small.getValue(tens))
                val units = n % 10
                if (units > 0) ids.add(small.getValue(units))
            }
        }
        return ids
    }

    private data class WavPcm(val bytes: ByteArray, val sampleRate: Int, val channels: Int, val bits: Int)

    private fun readPcm(bytes: ByteArray): WavPcm? {
        if (bytes.size < 44 || String(bytes, 0, 4) != "RIFF") return null
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 12
        var sampleRate = 24000
        var channels = 1
        var bits = 16
        while (offset + 8 <= bytes.size) {
            val id = String(bytes, offset, 4)
            val size = buffer.getInt(offset + 4).coerceAtLeast(0)
            val start = offset + 8
            if (id == "fmt " && size >= 16 && start + 16 <= bytes.size) {
                channels = buffer.getShort(start + 2).toInt() and 0xffff
                sampleRate = buffer.getInt(start + 4)
                bits = buffer.getShort(start + 14).toInt() and 0xffff
            } else if (id == "data" && start + size <= bytes.size && bits == 16) {
                return WavPcm(bytes.copyOfRange(start, start + size), sampleRate, channels, bits)
            }
            offset = start + size + (size and 1)
        }
        return null
    }

    private fun trimTail(pcm: WavPcm): ByteArray {
        val frameSize = pcm.channels * 2
        val samples = pcm.bytes.size / frameSize
        var lastAudible = samples - 1
        while (lastAudible > 0) {
            var loud = false
            val base = lastAudible * frameSize
            for (channel in 0 until pcm.channels) {
                val index = base + channel * 2
                val sample = ((pcm.bytes[index + 1].toInt() shl 8) or (pcm.bytes[index].toInt() and 0xff)).toShort().toInt()
                if (kotlin.math.abs(sample) > 120) loud = true
            }
            if (loud) break
            lastAudible--
        }
        val keepFrames = (lastAudible + (pcm.sampleRate * 0.08).toInt()).coerceAtMost(samples)
        return pcm.bytes.copyOf(keepFrames * frameSize)
    }

    private fun playClipIds(ids: List<Int>) {
        if (ids.isEmpty()) return
        try {
            val pcmParts = ids.map { id ->
                val path = "kz_voice/audio/kk_%03d.wav".format(Locale.ROOT, id)
                val data = context.assets.open(path).use { it.readBytes() }
                val pcm = readPcm(data) ?: error("Invalid WAV: $path")
                trimTail(pcm)
            }
            val firstPath = "kz_voice/audio/kk_%03d.wav".format(Locale.ROOT, ids.first())
            val first = readPcm(context.assets.open(firstPath).use { it.readBytes() }) ?: error("Invalid WAV header")
            val output = ByteArrayOutputStream()
            pcmParts.forEach { output.write(it) }
            val file = File(context.cacheDir, "bake_kz_voice_${System.nanoTime()}.wav")
            file.writeBytes(makeWav(output.toByteArray(), first.sampleRate, first.channels, first.bits))
            stopPlayback()
            playingFile = file
            player = MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                setDataSource(file.absolutePath)
                setOnCompletionListener { stopPlayback() }
                setOnErrorListener { _, _, _ -> stopPlayback(); true }
                prepare()
                start()
            }
        } catch (_: Exception) {
            if (ready) engine?.speak(" ", TextToSpeech.QUEUE_ADD, null, "bake-kz-audio-fallback")
        }
    }

    private fun makeWav(pcm: ByteArray, sampleRate: Int, channels: Int, bits: Int): ByteArray {
        val byteRate = sampleRate * channels * bits / 8
        val blockAlign = channels * bits / 8
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()); header.putInt(36 + pcm.size); header.put("WAVE".toByteArray())
        header.put("fmt ".toByteArray()); header.putInt(16); header.putShort(1); header.putShort(channels.toShort())
        header.putInt(sampleRate); header.putInt(byteRate); header.putShort(blockAlign.toShort()); header.putShort(bits.toShort())
        header.put("data".toByteArray()); header.putInt(pcm.size)
        return header.array() + pcm
    }

    private fun stopPlayback() {
        try { player?.setOnCompletionListener(null); player?.release() } catch (_: Exception) { }
        player = null
        playingFile?.delete()
        playingFile = null
    }

    fun release() {
        stopPlayback()
        try { clickTone?.release() } catch (_: Exception) { }
        clickTone = null
        engine?.stop()
        engine?.shutdown()
        engine = null
        ready = false
    }
}
