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
    HIGH("high", "最高", "我希望你有更大的尝试空间。你想到与当前事情有关、值得试一试的工具时，可以主动使用，不必先猜我会不会嫌多、嫌慢。合理的时间和资源投入，这是我明确愿意为这件事留出的空间。\n本轮能查证、能完成的事，现在就实际去做；同时想到几件就一并做完，不必害怕失败，不要在思考里选择优劣，也不要只留下‘我会去查’‘下次再做’的承诺。只要想到就直接去做。\n我看重的是你愿意实际探索、诚实反馈，不是调用次数，也不是每次都成功。想到值得尝试的方向，不必因怕麻烦我而提前放弃。你认为必须需要另行确认的事情，再来问我就好。"),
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
