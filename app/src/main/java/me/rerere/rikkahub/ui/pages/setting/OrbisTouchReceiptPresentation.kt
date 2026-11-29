package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.data.orbis.sentinel.SentinelIngressReceipt

internal fun touchReceiptOutcome(receipt: SentinelIngressReceipt): String = when (receipt.reason) {
    "event_before_rule_activation" -> "已收到，但触摸时间早于规则生效时间；请核对设备的 Unix 毫秒时间戳，旧事件不会补发"
    "event_before_human_resume" -> "已收到，但触摸发生在总开关恢复之前；旧事件不会补发"
    "human_master_paused" -> "收到触摸时自动唤醒已关闭；恢复后仅处理新的真实触摸"
    "no_enabled_touch_rules" -> "收到触摸时没有启用的触摸规则"
    "event_clock_invalid" -> "已收到，但设备时间超过允许的偏差；请核对设备时钟和 Unix 毫秒单位"
    else -> when (receipt.status) {
        "accepted" -> "已交给 ${receipt.delivered} 条规则处理（不代表 AI 已回复）"
        "no_rules" -> "已收到，但当时没有符合时间条件的启用规则；旧回执未记录具体原因"
        "suppressed" -> "已收到，本次未唤醒；检查总开关、冷却和规则条件"
        "rejected" -> "已收到，但事件时间不合适"
        "processing" -> "正在处理，勿重复发送"
        else -> "结果尚未确认，请核对原会话，勿重复发送"
    }
}
