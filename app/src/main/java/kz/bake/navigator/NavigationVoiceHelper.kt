package kz.bake.navigator

import android.content.Context
import android.media.AudioAttributes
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
        val result = tts.setLanguage(language) >= TextToSpeech.LANG_AVAILABLE
        if (result) selectedLanguage = "ru"
        return result
    }

    fun speakClip(id: Int) {
        if (selectedLanguage == "kk") playClipIds(listOf(id))
    }

    fun speakClips(vararg ids: Int) {
        if (selectedLanguage == "kk") playClipIds(ids.toList())
    }

    fun speakEvent(kazakhClipId: Int, russianText: String) {
        if (selectedLanguage == "kk") playClipIds(listOf(kazakhClipId)) else speak(russianText)
    }

    fun speak(text: String) {
        if (text.isNotBlank() && ready && selectedLanguage == "ru") {
            engine?.speak(text, TextToSpeech.QUEUE_ADD, null, "bake-navigation")
        }
    }

    fun speakNavigationStep(type: String, modifier: String, exit: Int, distanceMeters: Int) {
        if (selectedLanguage != "kk") return
        val immediate = distanceMeters <= 35
        val directionId = when (modifier) {
            "left", "sharp left" -> 10
            "right", "sharp right" -> 9
            "slight left" -> 12
            "slight right" -> 11
            "straight" -> 8
            "uturn" -> 15
            else -> 8
        }
        if (type == "arrive") {
            playClipIds(listOf(if (immediate) 49 else 48))
            return
        }
        if (immediate) {
            val id = when (type) {
                "roundabout", "rotary" -> if (exit == 2) 22 else 21
                "exit roundabout", "exit rotary" -> if (exit == 2) 22 else 8
                else -> when (modifier) {
                    "left", "slight left", "sharp left" -> 35
                    "right", "slight right", "sharp right" -> 34
                    else -> directionId
                }
            }
            playClipIds(listOf(id))
            return
        }
        val distance = ((distanceMeters + 5) / 10) * 10
        val fixed = when {
            type == "turn" || type == "end of road" -> when {
                distance == 300 && modifier == "right" -> 25
                distance == 300 && modifier == "left" -> 26
                distance == 200 && modifier == "right" -> 27
                distance == 200 && modifier == "left" -> 28
                distance == 100 -> 29
                distance == 50 && modifier == "right" -> 30
                distance == 50 && modifier == "left" -> 31
                else -> null
            }
            type == "roundabout" || type == "rotary" -> if (exit == 2) 22 else 21
            type == "exit roundabout" || type == "exit rotary" -> if (exit == 2) 22 else 8
            type == "fork" && modifier == "straight" -> 16
            type == "merge" && modifier.contains("right") -> 17
            type == "merge" && modifier.contains("left") -> 18
            type == "on ramp" || type == "off ramp" -> if (modifier.contains("left")) 14 else 13
            type == "new name" || type == "continue" -> 8
            else -> null
        }
        if (fixed != null) {
            playClipIds(listOf(fixed))
            return
        }
        val suffix = when {
            modifier.contains("left") -> 150
            modifier.contains("right") -> 149
            else -> 151
        }
        if (type == "turn" || type == "end of road" || type == "fork") {
            playClipIds(numberClipIds(distance.coerceIn(0, 10000)) + suffix)
        } else {
            playClipIds(listOf(directionId))
        }
    }

    fun speakSpeedLimit(limitKmh: Int) {
        if (selectedLanguage == "kk") playClipIds(listOf(55, 152) + numberClipIds(limitKmh.coerceIn(0, 10000)) + 153)
        else speak("Внимание. Ограничение скорости $limitKmh километров в час")
    }

    private fun numberClipIds(value: Int): List<Int> {
        if (value == 0) return listOf(107)
        if (value == 10000) return listOf(148)
        var n = value
        val ids = mutableListOf<Int>()
        if (n >= 1000) {
            val thousands = n / 1000
            ids.addAll(when (thousands) {
                1 -> listOf(144)
                2 -> listOf(145)
                3 -> listOf(146)
                5 -> listOf(147)
                else -> numberClipIds(thousands) + 144
            })
            n %= 1000
        }
        val hundreds = mapOf(100 to 135, 200 to 136, 300 to 137, 400 to 138, 500 to 139, 600 to 140, 700 to 141, 800 to 142, 900 to 143)
        val h = (n / 100) * 100
        if (h > 0) ids.add(hundreds.getValue(h))
        n %= 100
        val small = mapOf(1 to 108, 2 to 109, 3 to 110, 4 to 111, 5 to 112, 6 to 113, 7 to 114, 8 to 115, 9 to 116, 10 to 117, 11 to 118, 12 to 119, 13 to 120, 14 to 121, 15 to 122, 16 to 123, 17 to 124, 18 to 125, 19 to 126, 20 to 127, 30 to 128, 40 to 129, 50 to 130, 60 to 131, 70 to 132, 80 to 133, 90 to 134)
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
            // Keep route guidance silent rather than speaking an unrelated phrase.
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
        engine?.stop()
        engine?.shutdown()
        engine = null
        ready = false
    }
}
