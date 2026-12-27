package com.lover.connect

/** Separate destinations, not anchors into one long screen. */
enum class BridgeSection(val title: String, val description: String) {
    CONNECTION("总开关与权限", "开启陪伴服务 · 一步步授系统权限"),
    VISION("屏幕观察", "AI 亲眼看屏幕 · 无视觉时填备用模型"),
    REST("休息与防沉迷", "刷太久提醒 · 交给 AI 统一管理"),
    LOCATION("位置围栏", "到家出门报备 · 地点提醒"),
    CONTEXT("设备与通知感知", "电量音乐 · 通知摘要与隐私开关"),
    CONTROLS("哄睡锁屏与锁应用", "锁屏倒计时 · 查看与一键解锁"),
    SENTINEL("主动唤醒与哨兵", "定时/围栏/看屏 · 总开关与 AI 规则"),
    LOCAL("闹钟 · 天气 · 纪念日", "本地闹钟 · 城市天气 · 纪念日"),
}
