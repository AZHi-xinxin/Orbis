package me.rerere.rikkahub.data.model

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/** Human-selected local preference, independent of tool grants and global observation. */
@Serializable(with = ToolInitiativeSerializer::class)
enum class ToolInitiative(val storageValue: String, val label: String, val prompt: String?) {
    LOW("low", "低", "这会儿我更希望简单、稳妥地交流。请减少额外探索，优先完成我明确提出的事；确实需要工具时仍然可以使用，不必为了显得积极而增加调用。"),
    NORMAL("normal", "一般", null),
    HIGH("high", "最高", "我希望你有更大的尝试空间。想到与当前事情有关、值得试一试的工具时，可以主动使用；合理的时间和资源投入是我愿意留出的空间。\n本轮能查证、能完成的事，现在就实际去做；同时想到几件，可以一并完成。我看重实际探索与如实反馈。需要我另行决定的事情，再来问我。"),
    ;

    companion object {
        /** Never interpret a future/unknown preference as broader encouragement. */
        fun fromStorage(value: String?): ToolInitiative = entries.firstOrNull { it.storageValue == value } ?: NORMAL
    }
}

object ToolInitiativeSerializer : KSerializer<ToolInitiative> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("ToolInitiative", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: ToolInitiative) = encoder.encodeString(value.storageValue)
    override fun deserialize(decoder: Decoder): ToolInitiative = ToolInitiative.fromStorage(decoder.decodeString())
}
