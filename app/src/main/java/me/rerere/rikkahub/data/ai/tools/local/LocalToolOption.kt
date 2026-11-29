package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
sealed class LocalToolOption {
    @Serializable
    @SerialName("orbis_topics")
    data object Topics : LocalToolOption()
    @Serializable
    @SerialName("orbis_web_shortcuts")
    data object WebShortcuts : LocalToolOption()

    @Serializable
    @SerialName("orbis_cardtable")
    data object CardTable : LocalToolOption()

    @Serializable
    @SerialName("orbis_heartprison")
    data object HeartPrison : LocalToolOption()

    @Serializable
    @SerialName("orbis_drawguess")
    data object DrawGuess : LocalToolOption()

    @Serializable
    @SerialName("orbis_undercover")
    data object Undercover : LocalToolOption()

    @Serializable
    @SerialName("orbis_werewolf")
    data object Werewolf : LocalToolOption()

    @Serializable
    @SerialName("orbis_tabletop_submit")
    data object TabletopSubmission : LocalToolOption()

    @Serializable
    @SerialName("orbis_skill_register")
    data object SkillBinding : LocalToolOption()

    @Serializable
    @SerialName("orbis_community")
    data object Community : LocalToolOption()

    @Serializable
    @SerialName("orbis_agent_work")
    data object AgentWork : LocalToolOption()

    @Serializable
    @SerialName("orbis_phone_control")
    data object PhoneControl : LocalToolOption()

    @Serializable
    @SerialName("orbis_shizuku")
    data object Shizuku : LocalToolOption()

    @Serializable
    @SerialName("orbis_root")
    data object Root : LocalToolOption()

    @Serializable
    @SerialName("orbis_personal_plugins")
    data object PersonalPlugins : LocalToolOption()

    @Serializable
    @SerialName("orbis_self_check")
    data object SelfCheck : LocalToolOption()

    @Serializable
    @SerialName("orbis_message_recall")
    data object MessageRecall : LocalToolOption()

    @Serializable
    @SerialName("orbis_conversation_settings")
    data object ConversationSettings : LocalToolOption()

    @Serializable
    @SerialName("javascript_engine")
    data object JavascriptEngine : LocalToolOption()

    @Serializable
    @SerialName("time_info")
    data object TimeInfo : LocalToolOption()

    @Serializable
    @SerialName("clipboard")
    data object Clipboard : LocalToolOption()

    @Serializable
    @SerialName("tts")
    data object Tts : LocalToolOption()

    @Serializable
    @SerialName("ask_user")
    data object AskUser : LocalToolOption()

    @Serializable
    @SerialName("screen_time")
    data object ScreenTime : LocalToolOption()

    @Serializable
    @SerialName("calendar")
    data object Calendar : LocalToolOption()

    @Serializable
    @SerialName("orbis_companion_native")
    data object CompanionDevice : LocalToolOption()

    @Serializable
    @SerialName("orbis_companion_memory")
    data object CompanionMemory : LocalToolOption()

    @Serializable
    @SerialName("orbis_bluetooth_toy")
    data object BluetoothToy : LocalToolOption()

    @Serializable
    @SerialName("orbis_local_garden")
    data object LocalGarden : LocalToolOption()

    @Serializable
    @SerialName("orbis_local_reading")
    data object LocalReading : LocalToolOption()

    @Serializable
    @SerialName("orbis_local_soup")
    data object LocalSoup : LocalToolOption()

    @Serializable
    @SerialName("orbis_local_gallery")
    data object LocalGallery : LocalToolOption()

    @Serializable
    @SerialName("orbis_human_health")
    data object HumanHealth : LocalToolOption()

    @Serializable
    @SerialName("orbis_desire")
    data object LocalDesire : LocalToolOption()

    @Serializable
    @SerialName("orbis_theme")
    data object ThemeDesign : LocalToolOption()

    @Serializable
    @SerialName("orbis_market_creations")
    data object CreationMarket : LocalToolOption()

    @Serializable
    @SerialName("orbis_music")
    data object LocalMusic : LocalToolOption()

    @Serializable
    @SerialName("orbis_context_pruning")
    data object ContextPruning : LocalToolOption()
}
