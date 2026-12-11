package kz.bake.bake_navigator

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Build
import android.util.Log
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

class KazakhVoiceBridge(
    private val context: Context,
    messenger: BinaryMessenger
) : MethodChannel.MethodCallHandler {
    private val channel = MethodChannel(messenger, "kz.bake.navigator/kazakh_voice")
    private var player: MediaPlayer? = null
    private var playingFile: File? = null
    private var pendingResult: MethodChannel.Result? = null
    private var volume = 1f
    private var playbackRate = 1f

    init {
        channel.setMethodCallHandler(this)
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "playClips" -> {
                val ids = (call.arguments as? List<*>)?.mapNotNull { (it as? Number)?.toInt() }.orEmpty()
                if (ids.isEmpty()) {
                    result.success(null)
                } else if (playClipIds(ids, result)) {
                    // Complete the channel call after the full WAV sequence plays.
                } else {
                    result.error("KAZAKH_WAV_FAILED", "Could not load the requested Kazakh WAV clips.", null)
                }
            }
            "stop" -> {
                stopPlayback()
                result.success(null)
            }
            "setVolume" -> {
                volume = (call.argument<Number>("volume")?.toFloat() ?: 1f).coerceIn(0f, 1f)
                player?.setVolume(volume, volume)
                result.success(null)
            }
            "setRate" -> {
                playbackRate = (call.argument<Number>("rate")?.toFloat() ?: 1f).coerceIn(0.8f, 1.2f)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    try {
                        val current = player
                        if (current != null) current.playbackParams = current.playbackParams.setSpeed(playbackRate)
                    } catch (error: Exception) {
                        Log.w("BAKE-KZ-Voice", "Playback rate not supported", error)
                    }
                }
                result.success(null)
            }
            else -> result.notImplemented()
        }
    }

    private data class WavPcm(
        val bytes: ByteArray,
        val sampleRate: Int,
        val channels: Int,
        val bits: Int
    )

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
            if (start + size > bytes.size) return null
            if (id == "fmt " && size >= 16) {
                channels = buffer.getShort(start + 2).toInt() and 0xffff
                sampleRate = buffer.getInt(start + 4)
                bits = buffer.getShort(start + 14).toInt() and 0xffff
            } else if (id == "data" && bits == 16) {
                return WavPcm(bytes.copyOfRange(start, start + size), sampleRate, channels, bits)
            }
            offset = start + size + (size and 1)
        }
        return null
    }

    private fun trimTail(pcm: WavPcm): ByteArray {
        val frameSize = pcm.channels * 2
        val samples = pcm.bytes.size / frameSize
        if (samples <= 0) return pcm.bytes
        var lastAudible = samples - 1
        while (lastAudible > 0) {
            var loud = false
            val base = lastAudible * frameSize
            for (channelIndex in 0 until pcm.channels) {
                val index = base + channelIndex * 2
                val sample = ((pcm.bytes[index + 1].toInt() shl 8) or
                    (pcm.bytes[index].toInt() and 0xff)).toShort().toInt()
                if (kotlin.math.abs(sample) > 120) loud = true
            }
            if (loud) break
            lastAudible--
        }
        val keepFrames = (lastAudible + (pcm.sampleRate * 0.08).toInt()).coerceAtMost(samples)
        return pcm.bytes.copyOf(keepFrames * frameSize)
    }

    private fun playClipIds(ids: List<Int>, result: MethodChannel.Result): Boolean {
        return try {
            val pcmParts = ids.map { id ->
                require(id in 1..158) { "Invalid Kazakh clip id: $id" }
                val path = "flutter_assets/assets/kz_voice/audio/kk_%03d.wav".format(Locale.ROOT, id)
                val bytes = context.assets.open(path).use { it.readBytes() }
                val pcm = readPcm(bytes) ?: error("Invalid WAV: $path")
                trimTail(pcm)
            }
            val firstPath = "flutter_assets/assets/kz_voice/audio/kk_%03d.wav".format(Locale.ROOT, ids.first())
            val firstBytes = context.assets.open(firstPath).use { it.readBytes() }
            val first = readPcm(firstBytes) ?: error("Invalid WAV header")
            val output = ByteArrayOutputStream()
            pcmParts.forEach { output.write(it) }
            val file = File(context.cacheDir, "bake_kz_voice_${System.nanoTime()}.wav")
            file.writeBytes(makeWav(output.toByteArray(), first.sampleRate, first.channels, first.bits))
            stopPlayback()
            playingFile = file
            pendingResult = result
            player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(file.absolutePath)
                setVolume(volume, volume)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    try { playbackParams = playbackParams.setSpeed(playbackRate) } catch (_: Exception) { }
                }
                setOnCompletionListener { finishPlayback() }
                setOnErrorListener { _, what, extra ->
                    val callback = pendingResult
                    pendingResult = null
                    releasePlayer()
                    callback?.error("KAZAKH_WAV_MEDIA_ERROR", "MediaPlayer error $what/$extra", null)
                    true
                }
                prepare()
                start()
            }
            true
        } catch (error: Exception) {
            Log.e("BAKE-KZ-Voice", "WAV playback failed", error)
            stopPlayback()
            false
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

    private fun finishPlayback() {
        val callback = pendingResult
        pendingResult = null
        releasePlayer()
        callback?.success(null)
    }

    private fun stopPlayback() {
        val callback = pendingResult
        pendingResult = null
        releasePlayer()
        callback?.success(null)
    }

    private fun releasePlayer() {
        try { player?.setOnCompletionListener(null); player?.setOnErrorListener(null); player?.release() } catch (_: Exception) { }
        player = null
        playingFile?.delete()
        playingFile = null
    }

    fun close() {
        stopPlayback()
        channel.setMethodCallHandler(null)
    }
}
