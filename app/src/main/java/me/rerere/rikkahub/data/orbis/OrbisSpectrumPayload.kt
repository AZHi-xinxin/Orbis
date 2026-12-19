package me.rerere.rikkahub.data.orbis

import java.time.Instant
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.OrbisMemoryAtlas as Atlas

/** Only the validated ST snapshot enters this projection. Keep the same star indices. */
internal fun spectrumPayload(snapshot: Atlas.Snapshot): String {
    require(snapshot.stars.size <= 2000 && snapshot.edges.size <= 5000)
    return buildJsonObject {
        putJsonArray("nodes") {
            for (star in snapshot.stars) {
                val kind = when (star.type) {
                    "情感" -> "emotion"
                    "学习" -> "learning"
                    "规划" -> "planning"
                    "工具" -> "tool-card"
                    else -> error("unsupported_spectrum_type")
                }
                val time = Instant.parse(star.storedAt).toEpochMilli()
                require(time in 0L..253402271999999L)
                addJsonObject {
                    put("t", time)
                    put("k", kind)
                }
            }
        }
        putJsonArray("links") {
            for ((a, b) in snapshot.edges) {
                require(a in snapshot.stars.indices && b in snapshot.stars.indices && a != b)
                addJsonArray {
                    add(minOf(a, b))
                    add(maxOf(a, b))
                }
            }
        }
    }.toString()
}
