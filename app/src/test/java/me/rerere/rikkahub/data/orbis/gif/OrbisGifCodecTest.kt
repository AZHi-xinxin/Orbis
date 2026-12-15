package me.rerere.rikkahub.data.orbis.gif

import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.OrbisEventMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.OrbisAnimatedGifTurn
import me.rerere.rikkahub.data.model.PreparedAnimatedGifResult
import me.rerere.rikkahub.data.model.projectOrbisAnimatedGifForRequest
import me.rerere.rikkahub.data.orbis.OrbisStickerImages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbisGifCodecTest {

    private fun makeSolidFrame(w: Int, h: Int, argb: Int, rectX: Int = -1, rectY: Int = -1, rectW: Int = 0, rectH: Int = 0, rectColor: Int = argb): IntArray {
        val px = IntArray(w * h) { argb }
        if (rectX >= 0 && rectY >= 0 && rectW > 0 && rectH > 0) {
            for (y in rectY until minOf(h, rectY + rectH)) {
                for (x in rectX until minOf(w, rectX + rectW)) {
                    px[y * w + x] = rectColor
                }
            }
        }
        return px
    }

    @Test
    fun encodeAndDecodeRoundTripPreservesAnimationFramesAndTiming() {
        val w = 48
        val h = 48
        val frames = listOf(
            OrbisGifCodec.ScaledFrame(100, makeSolidFrame(w, h, 0xFF203040.toInt(), 4, 4, 16, 16, 0xFFFF0000.toInt())),
            OrbisGifCodec.ScaledFrame(120, makeSolidFrame(w, h, 0xFF203040.toInt(), 20, 4, 16, 16, 0xFF00FF00.toInt())),
            OrbisGifCodec.ScaledFrame(150, makeSolidFrame(w, h, 0xFF203040.toInt(), 20, 24, 16, 16, 0xFF0088FF.toInt())),
        )
        val gifBytes = OrbisGifCodec.encodeGif(w, h, frames, maxColors = 32)
        assertTrue(OrbisGifCodec.isGifHeader(gifBytes))
        assertEquals(0x3B.toByte(), gifBytes.last())

        val probed = OrbisGifCodec.probe(gifBytes)
        assertNotNull(probed)
        assertEquals(w, probed!!.width)
        assertEquals(h, probed.height)
        assertEquals(3, probed.frameCount)
        assertTrue(probed.isAnimated)
        assertEquals(370, probed.totalDurationMs)

        val decoded = OrbisGifCodec.decode(gifBytes)
        assertEquals(3, decoded.frames.size)
        assertEquals(0, decoded.frames[0].timestampMs)
        assertEquals(100, decoded.frames[1].timestampMs)
        assertEquals(220, decoded.frames[2].timestampMs)

        // Verify distinct pixel color in moved block across frames (delta compositing worked!)
        val p0 = decoded.frames[0].pixels[10 * w + 10]
        val p1 = decoded.frames[1].pixels[10 * w + 26]
        val p2 = decoded.frames[2].pixels[30 * w + 26]
        assertTrue(((p0 ushr 16) and 0xFF) > 200) // red
        assertTrue(((p1 ushr 8) and 0xFF) > 200)  // green
        assertTrue((p2 and 0xFF) > 200)           // blue
    }

    @Test
    fun selectKeyFramesCatchesLocalizedMidLoopFlashInChronologicalOrder() {
        val w = 64
        val h = 64
        val base = makeSolidFrame(w, h, 0xFFF0F0F0.toInt())
        val flashCaption = makeSolidFrame(w, h, 0xFFF0F0F0.toInt(), 4, 44, 56, 16, 0xFF101010.toInt())
        val endPose = makeSolidFrame(w, h, 0xFF304060.toInt())

        val decodedFrames = (0 until 10).map { i ->
            val px = when (i) {
                5 -> flashCaption
                9 -> endPose
                else -> base
            }
            DecodedGifFrame(index = i, timestampMs = i * 100, delayMs = 100, pixels = px)
        }
        val decoded = DecodedGif(w, h, 1000, decodedFrames)
        val picked = OrbisGifCodec.selectKeyFrames(decoded, maxFrames = 4)
        assertEquals(4, picked.size)
        val indices = picked.map { it.frameIndex }
        assertEquals(indices.sorted(), indices) // strictly chronological
        assertTrue("Opening frame 0 must be selected", 0 in indices)
        assertTrue("Mid-loop localized flash frame 5 must be caught", 5 in indices)
        assertTrue("Closing frame 9 must be selected", 9 in indices)
    }

    @Test
    fun compressAnimatedGifShrinksOversizedGifUnderByteAndDimensionLimits() {
        val w = 400
        val h = 400
        // Build noisy 10-frame 400x400 GIF that exceeds 320px and 40 KB
        val frames = (0 until 10).map { fi ->
            val px = IntArray(w * h) { idx ->
                val x = idx % w
                val y = idx / w
                val r = ((x * 3 + fi * 29) and 0xFF)
                val g = ((y * 5 + fi * 17) and 0xFF)
                val b = (((x xor y) + fi * 43) and 0xFF)
                (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            OrbisGifCodec.ScaledFrame(100, px)
        }
        val oversized = OrbisGifCodec.encodeGif(w, h, frames, maxColors = 128)
        assertTrue("Expected large input GIF > 60 KB, was ${oversized.size}", oversized.size > 60 * 1024)

        val compressed = OrbisGifCodec.compressAnimatedGif(oversized, maxBytes = 64 * 1024, maxEdge = 240)
        assertTrue(compressed.wasCompressed)
        assertTrue("Compressed bytes ${compressed.bytes.size} <= 64 KB", compressed.bytes.size <= 64 * 1024)
        assertTrue(compressed.width <= 240 && compressed.height <= 240)
        assertTrue("Must remain animated", compressed.frameCount > 1)
        val inspected = OrbisStickerImages.inspect(compressed.bytes)
        assertEquals("gif", inspected.format)
        assertEquals(compressed.width, inspected.width)
        assertEquals(compressed.height, inspected.height)

        // Impossibly tiny limit throws explicit GifTooLargeException naming KB limit
        val ex = assertThrows(GifTooLargeException::class.java) {
            OrbisGifCodec.compressAnimatedGif(oversized, maxBytes = 2048, maxEdge = 240)
        }
        assertTrue(ex.message.orEmpty().contains("2 KB"))
    }

    @Test
    fun animatedGifProjectionExpandsOnlyCurrentTurnAndPreservesHistoricalSingleImage() = runTest {
        val histUser = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Image("file:///old.gif")),
        )
        val assistantReply = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("haha")),
        )
        val curUser = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Text("看这个动图"),
                UIMessagePart.Image("file:///cur.gif"),
                UIMessagePart.Image("file:///static.png"),
            ),
        )
        val expandCalls = mutableListOf<String>()
        val projected = projectOrbisAnimatedGifForRequest(
            messages = listOf(histUser, assistantReply, curUser),
            modelSupportsImages = true,
            expandGif = { img, _ ->
                expandCalls += img.url
                if (img.url.endsWith(".gif")) {
                    PreparedAnimatedGifResult.Expanded(
                        totalFrames = 14,
                        totalDurationMs = 1400,
                        keyframeTimestampsMs = listOf(0, 500, 1200),
                        keyframeImageUrls = listOf("file:///f0.jpg", "file:///f1.jpg", "file:///f2.jpg"),
                    )
                } else {
                    PreparedAnimatedGifResult.NotAnimatedGif
                }
            },
        )

        // Historical turn must NOT be expanded
        assertEquals(listOf("file:///cur.gif", "file:///static.png"), expandCalls)
        assertEquals(1, projected[0].parts.size)
        assertEquals("file:///old.gif", (projected[0].parts[0] as UIMessagePart.Image).url)

        // Current turn expands cur.gif into ST-safe note + 3 keyframes, keeping static.png untouched
        val curParts = projected[2].parts
        val texts = curParts.filterIsInstance<UIMessagePart.Text>().map { it.text }
        val images = curParts.filterIsInstance<UIMessagePart.Image>().map { it.url }
        assertTrue(texts.any { it.contains("附件素材·动图关键帧（非人类原话）") && it.contains("14 帧") && it.contains("0.0s") })
        assertEquals(listOf("file:///f0.jpg", "file:///f1.jpg", "file:///f2.jpg", "file:///static.png"), images)

        // Text-only model leaves everything untouched
        val textModelProjected = projectOrbisAnimatedGifForRequest(
            messages = listOf(curUser),
            modelSupportsImages = false,
            expandGif = { _, _ -> error("should not run for text-only model") },
        )
        assertEquals(listOf(curUser), textModelProjected)
    }

    private fun buildExactSizeGif(targetBytes: Int, frames: Int = 2): ByteArray {
        val base = OrbisGifCodec.encodeGif(
            width = 16,
            height = 16,
            frames = (0 until frames).map { fi ->
                val color = if (fi == frames - 1) 0xFF102030.toInt() else 0xFFEFEFEF.toInt()
                OrbisGifCodec.ScaledFrame(100, makeSolidFrame(16, 16, color))
            },
            maxColors = 8,
        )
        val delta = targetBytes - base.size
        if (delta <= 0) return base
        // Insert a valid GIF comment extension (0x21 0xFE [sub-blocks] 0x00) before trailer 0x3B
        // Header+terminator overhead = 3 bytes; each sub-block adds 1 length byte for up to 255 payload bytes
        val out = java.io.ByteArrayOutputStream(targetBytes)
        out.write(base, 0, base.size - 1) // strip 0x3B
        out.write(0x21)
        out.write(0xFE)
        var remaining = delta - 3 // remaining bytes for sub-block headers + payloads
        while (remaining > 0) {
            val chunk = when {
                remaining == 257 -> 254
                else -> minOf(255, remaining - 1)
            }
            require(chunk in 1..255) { "invalid pad chunk=$chunk remaining=$remaining" }
            out.write(chunk)
            out.write(ByteArray(chunk) { 'a'.code.toByte() })
            remaining -= (1 + chunk)
        }
        out.write(0x00) // comment block terminator
        out.write(0x3B) // trailer
        return out.toByteArray()
    }

    @Test
    fun exact512KiBPassesUntouchedAnd512KiBPlus1TriggersCompression() {
        val limit = 512 * 1024 // 524,288 bytes
        val exact512 = buildExactSizeGif(limit, frames = 3)
        assertEquals(limit, exact512.size)
        val pass = OrbisGifCodec.compressAnimatedGif(exact512, maxBytes = limit, maxEdge = 320, maxFrames = 300)
        assertFalse("Exact 512 KiB GIF must pass fast path untouched", pass.wasCompressed)
        assertEquals(limit, pass.bytes.size)

        val overByOne = buildExactSizeGif(limit + 1, frames = 3)
        assertEquals(limit + 1, overByOne.size)
        val compressed = OrbisGifCodec.compressAnimatedGif(overByOne, maxBytes = limit, maxEdge = 320, maxFrames = 300)
        assertTrue("512 KiB + 1 B must trigger re-encoding", compressed.wasCompressed)
        assertTrue(compressed.bytes.size <= limit)
        assertEquals(300, compressed.totalDurationMs)
    }

    @Test
    fun frameCount300PassesFastPathAnd301ReencodesPreservingTailFrameAndFullDuration() {
        val limit = 512 * 1024
        val w = 32
        val h = 32
        val calm = makeSolidFrame(w, h, 0xFFE8E8E8.toInt())
        val endingCaption = makeSolidFrame(w, h, 0xFFE8E8E8.toInt(), 2, 22, 28, 8, 0xFF101010.toInt())

        val frames300 = (0 until 300).map { i ->
            OrbisGifCodec.ScaledFrame(100, if (i >= 296) endingCaption else calm)
        }
        val gif300 = OrbisGifCodec.encodeGif(w, h, frames300, maxColors = 8)
        assertTrue("300-frame compact GIF should be <= 512 KiB", gif300.size <= limit)
        val res300 = OrbisGifCodec.compressAnimatedGif(gif300, maxBytes = limit, maxEdge = 320, maxFrames = 300)
        assertFalse("300-frame GIF <= 512 KiB passes fast path", res300.wasCompressed)
        assertEquals(300, res300.frameCount)

        // 301 frames (even when <= 512 KiB!) must NOT bypass re-encoding; must preserve tail frame & full 30,100ms duration
        val frames301 = frames300 + OrbisGifCodec.ScaledFrame(100, endingCaption)
        val gif301 = OrbisGifCodec.encodeGif(w, h, frames301, maxColors = 8)
        assertTrue("301-frame compact GIF <= 512 KiB to prove frame-count check", gif301.size <= limit)
        val res301 = OrbisGifCodec.compressAnimatedGif(gif301, maxBytes = limit, maxEdge = 320, maxFrames = 300)
        assertTrue("301-frame GIF must re-encode to <= 300 frames", res301.wasCompressed)
        assertTrue(res301.frameCount in 2..300)
        assertEquals(30_100, res301.totalDurationMs)
        // Verify tail frame in compressed output still shows the dark ending caption bar
        val decodedCompressed = OrbisGifCodec.decode(res301.bytes, maxFrames = 300)
        val tailPx = decodedCompressed.frames.last().pixels[25 * w + 16]
        val tailLuma = (((tailPx ushr 16) and 0xFF) + ((tailPx ushr 8) and 0xFF) + (tailPx and 0xFF)) / 3
        assertTrue("Tail frame must retain dark ending caption (luma=$tailLuma)", tailLuma < 80)

        // Full-span vision keyframe extraction on 300-frame GIF where text ONLY appears at frames 296..299
        val visionKeyframes = OrbisGifCodec.decodeKeyFrames(gif300, maxKeyFrames = 5)
        assertEquals(300, visionKeyframes.totalFrameCount)
        assertEquals(30_000, visionKeyframes.totalDurationMs)
        assertTrue(
            "Vision keyframes must catch ending-only caption frame >= 296, got ${visionKeyframes.keyframes.map { it.frameIndex }}",
            visionKeyframes.keyframes.any { it.frameIndex >= 296 },
        )
    }

    @Test
    fun decodeKeyFramesCatchesLateWhiteFlashPinsTailFrameAndEnforcesCapOneBudget() {
        // Exact 300-frame GIF89a repro: gray[i] = i==299 ? 0 : i>=297 ? 255 : (i%5)*40
        // Last 5 frames: [0, 40, 255, 255, 0], total duration 30,000ms.
        val out = java.io.ByteArrayOutputStream()
        fun writeHex(hex: String) {
            for (i in hex.indices step 2) {
                out.write(hex.substring(i, i + 2).toInt(16))
            }
        }
        writeHex("47494638396101000100f70000")
        for (i in 0 until 256) {
            out.write(i); out.write(i); out.write(i)
        }
        for (i in 0 until 300) {
            val gray = when {
                i == 299 -> 0
                i >= 297 -> 255
                else -> (i % 5) * 40
            }
            writeHex("21f904000a0000002c0000000001000100000804")
            val lzw = 256 or (gray shl 9) or (257 shl 18)
            var shift = 0
            while (shift < 32) {
                out.write((lzw ushr shift) and 0xFF)
                shift += 8
            }
            out.write(0)
        }
        out.write(0x3B)
        val raw = out.toByteArray()

        // cap=1 MUST stay strictly <= 1 frame
        val cap1 = OrbisGifCodec.decodeKeyFrames(raw, maxKeyFrames = 1)
        assertEquals(300, cap1.totalFrameCount)
        assertEquals(30_000, cap1.totalDurationMs)
        assertEquals(listOf(0), cap1.keyframes.map { it.frameIndex })

        // cap=2 pins opening + true tail frame
        val cap2 = OrbisGifCodec.decodeKeyFrames(raw, maxKeyFrames = 2)
        assertEquals(listOf(0, 299), cap2.keyframes.map { it.frameIndex })

        // cap=5 stays <= 5 frames, catches ending white flash (297 or 298) AND pins true tail frame (299)!
        val cap5 = OrbisGifCodec.decodeKeyFrames(raw, maxKeyFrames = 5)
        val idx5 = cap5.keyframes.map { it.frameIndex }
        assertTrue("cap=5 must stay within budget, got $idx5", idx5.size <= 5)
        assertEquals(idx5.sorted(), idx5)
        assertTrue("Opening frame 0 pinned: $idx5", 0 in idx5)
        assertTrue("Late white flash 297/298 caught: $idx5", 297 in idx5 || 298 in idx5)
        assertTrue("True tail frame 299 pinned: $idx5", 299 in idx5)
    }

    @Test
    fun highResGifDecodeKeyFramesBoundsCandidateMemoryByDownscaling() {
        val w = 640
        val h = 640
        val frames = listOf(
            OrbisGifCodec.ScaledFrame(100, makeSolidFrame(w, h, 0xFF202020.toInt())),
            OrbisGifCodec.ScaledFrame(100, makeSolidFrame(w, h, 0xFFF0F0F0.toInt())),
            OrbisGifCodec.ScaledFrame(100, makeSolidFrame(w, h, 0xFF306090.toInt())),
        )
        val raw = OrbisGifCodec.encodeGif(w, h, frames, maxColors = 8)
        val span = OrbisGifCodec.decodeKeyFrames(raw, maxKeyFrames = 3)
        assertTrue("Output width ${span.width} <= 512", span.width <= OrbisGifLimits.MAX_KEYFRAME_EDGE_PX)
        assertTrue("Output height ${span.height} <= 512", span.height <= OrbisGifLimits.MAX_KEYFRAME_EDGE_PX)
        assertEquals(span.width * span.height, span.keyframes.first().pixels.size)
        assertEquals(listOf(0, 1, 2), span.keyframes.map { it.frameIndex })
    }

    @Test
    fun animatedGifProjectionNeverReusesOldGifPastSyntheticRecalledOrSentinelUserAndFreezesPerTurn() = runTest {
        val oldGifUser = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Image("file:///old.gif")))
        val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("ok")))
        val syntheticUser = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("synth")), isSynthetic = true)
        val recalledUser = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("recall")), orbisRecalled = true)
        val sentinelUser = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("sentinel")),
            orbisEvent = OrbisEventMetadata(recordId = "e1", source = "sentinel.x", eventId = "evt1", receivedAt = 1_700_000_000_000L),
        )

        for (trailing in listOf(syntheticUser, recalledUser, sentinelUser)) {
            var calls = 0
            val projected = projectOrbisAnimatedGifForRequest(
                messages = listOf(oldGifUser, reply, trailing),
                modelSupportsImages = true,
                expandGif = { _, _ ->
                    calls++
                    PreparedAnimatedGifResult.NotAnimatedGif
                },
            )
            assertEquals(0, calls)
            assertEquals(listOf(oldGifUser, reply, trailing), projected)
        }

        // Turn freezing: tool continuation reuses cached expansion without re-decoding
        var expandCalls = 0
        val gifTurn = OrbisAnimatedGifTurn(modelSupportsImages = true) { _, _ ->
            expandCalls++
            PreparedAnimatedGifResult.Expanded(
                totalFrames = 10,
                totalDurationMs = 1000,
                keyframeTimestampsMs = listOf(0, 500, 900),
                keyframeImageUrls = listOf("file:///g0.jpg", "file:///g1.jpg", "file:///g2.jpg"),
            )
        }
        val step0 = gifTurn.project(listOf(oldGifUser))
        val step1 = gifTurn.project(listOf(oldGifUser, reply))
        assertEquals(1, expandCalls)
        assertEquals(step0[0], step1[0])
    }

    @Test
    fun highResAnimatedGifCompressDownscalesDuringStreamingAndPreservesTail() {
        val w = 720
        val h = 720
        val openFrame = makeSolidFrame(w, h, 0xFFEFEFEF.toInt())
        val tailFrame = makeSolidFrame(w, h, 0xFF181818.toInt())
        val frames = (0 until 10).map { idx ->
            OrbisGifCodec.ScaledFrame(100, if (idx == 9) tailFrame else openFrame)
        }
        val raw = OrbisGifCodec.encodeGif(w, h, frames, maxColors = 8)
        val compressed = OrbisGifCodec.compressAnimatedGif(raw, maxBytes = 128 * 1024, maxEdge = 320, maxFrames = 64)
        assertTrue(compressed.wasCompressed)
        assertTrue("Compressed bytes ${compressed.bytes.size} <= 128 KiB", compressed.bytes.size <= 128 * 1024)
        assertTrue("Width ${compressed.width} <= 320", compressed.width <= 320)
        assertTrue("Height ${compressed.height} <= 320", compressed.height <= 320)
        assertEquals(1_000, compressed.totalDurationMs)
        val decoded = OrbisGifCodec.decode(compressed.bytes, maxFrames = 64)
        assertTrue(decoded.frames.size >= 2)
        val lastPx = decoded.frames.last().pixels[(decoded.height / 2) * decoded.width + (decoded.width / 2)]
        val lastLuma = (((lastPx ushr 16) and 0xFF) + ((lastPx ushr 8) and 0xFF) + (lastPx and 0xFF)) / 3
        assertTrue("Tail frame stays dark after streaming downscale (luma=$lastLuma)", lastLuma < 80)
    }
}
