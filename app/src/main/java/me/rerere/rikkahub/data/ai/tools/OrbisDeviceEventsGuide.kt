package me.rerere.rikkahub.data.ai.tools

internal val orbisDeviceEventsChapters = listOf(
    OrbisManualChapter("device_events", "外部设备：配对、投递与撤销", "系统设置 → 高级连接与通知 → Web 服务 → 外部设备事件接入", emptyList(), listOf(
        OrbisManualSection("人类接入", "为每个设备填写名称，选择助手与接收聊天，再点添加设备。默认只接收事件；人类勾选收到事件时允许AI回复后，设备才可请求唤醒。启动Web服务，复制此设备的连接配置给转发程序。每个设备使用独立密钥、固定来源和目标，网络地址变化后可重新复制；重新配对使旧密钥失效，撤销阻止后续投递并保留原聊天。"),
        OrbisManualSection("发送与回执", "POST /api/orbis/devices/events；Bearer使用人类复制的该设备密钥。JSON只接受event_id、text，可选occurred_at（实际事件Unix毫秒）与wake（默认false）。不能指定source、助手、会话或附件。先GET同路径/status确认target_available和allow_wake；超时或结果未知用/receipt?event_id=原ID查证。同一事件ID不可换正文重复投递，不自动重放旧事件。状态和回执仅读取，不请求模型。"),
        OrbisManualSection("三种用途", "本章用于任意设备的文字事件；StackChan真实触摸仍用同页独立触摸入口和既有哨兵规则，不传文字prompt。外部AI已生成好的完整回复仍走既有VPS/外部聊天直写接口，不要把已生成回复送到事件接口再让模型重说。设备事件会标明外部来源，不冒充人类当场发言；该设备密钥不能读取聊天上下文、他人的回执或管理其他连接。"),
        OrbisManualSection("手机限制", "设备需要能够连到手机Web服务；仅本机监听时外部设备不可达。后台休眠或断网时不保证持续接收；本接口不替用户自动启动服务、开放公网或更改网络。删除或移动接收聊天导致绑定失效时，重新在人类页面选择目标添加设备。")
    ))
)
