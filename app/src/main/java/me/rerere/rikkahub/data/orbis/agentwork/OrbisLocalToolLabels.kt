package me.rerere.rikkahub.data.orbis.agentwork

/**
 * Concise, accurate Chinese short remarks strictly for built-in Orbis local tools ONLY.
 *
 * External MCP tools (`mcp__*`), user plugins, and any unknown third-party tools intentionally
 * return `null` so the UI displays their raw original names without ever inventing explanations.
 */
internal val ORBIS_LOCAL_TOOL_REMARKS: Map<String, String> = linkedMapOf(
    // 核心目录、自检与配置
    DISCOVERY_TOOL to "按名称或用途查找工具参数",
    DEFERRED_CALL_TOOL to "调用已折叠目录里的工具",
    TOOL_FOLDING_TOOL to "自定义工具折叠与精简模式",
    TASK_TOOL to "记录与推进多步任务卡",
    "orbis_help" to "查阅 Orbis 功能说明书",
    "orbis_self_check" to "检查连接与配置自检",
    "orbis_configure" to "调整当前助手模型与配置",
    "orbis_propose_connection" to "提议新建模型/TTS/MCP连接",
    "ask_user" to "弹窗向人类提出选择题",

    // 上下文、记忆与对话窗口
    "compact" to "压缩当前对话上下文",
    "context_compaction_status" to "查看上下文压缩状态",
    "context_compaction_history" to "查看上下文压缩历史",
    "orbis_context_prune" to "清理旧工具与思考记录",
    "orbis_segment_archive" to "局部归档并自写片段摘要",
    "orbis_history_reasoning" to "按需查看或改写历史思考链",
    "orbis_reasoning_optimize" to "自主整理本窗口历史思考链",
    "orbis_memory" to "读写本机助手便签记忆",
    "recent_chats" to "列出最近聊天窗口",
    "conversation_search" to "搜索历史聊天原文",
    "conversation_read" to "分页阅读历史聊天原文",
    "orbis_list_windows" to "列出本助手全部聊天窗口",
    "orbis_return_to_chat" to "切换回到指定聊天窗口",
    "orbis_current_history" to "查看本窗分支与删除记录",
    "orbis_recall_message" to "撤回最近 AI 回复",
    "orbis_conversation_settings" to "修改本窗提示词与世界书",
    "orbis_list_current_images" to "列出当前对话图片编号",
    "orbis_st_self_model_authorize" to "请求人类原生授权 ST 模块一",
    "orbis_model_timeline" to "查看本窗模型切换记录",

    // 本机哨兵与身体/欲望
    "orbis_sentinel_guide" to "查哨兵类型与参数指南",
    "orbis_sentinel_list" to "列出本助手哨兵规则",
    "orbis_sentinel_read" to "读取单条哨兵规则详情",
    "orbis_sentinel_create" to "新建本机哨兵唤醒规则",
    "orbis_sentinel_update" to "修改已有哨兵唤醒规则",
    "orbis_sentinel_rebind" to "将哨兵迁移到当前窗口",
    "orbis_sentinel_pause" to "暂停单条哨兵规则",
    "orbis_sentinel_resume" to "恢复单条哨兵规则",
    "orbis_sentinel_delete" to "删除单条哨兵规则",
    "orbis_external_wake_display" to "管理外部唤醒折叠显示",
    "orbis_body" to "读写身体状态与唤醒驱动",
    "orbis_desire" to "记录与更新欲望和渴望",
    "orbis_pat" to "拍一拍与特效配置",

    // 边界与隐私室
    "orbis_boundary" to "管理 AI 自主边界开关",
    "orbis_boundary_recovery" to "查看与恢复边界限制",
    "orbis_private_room_list" to "列出隐私室记录目录",
    "orbis_private_room_read" to "阅读隐私室记录正文",
    "orbis_private_room_write" to "写入隐私室私密记录",
    "orbis_private_room_delete" to "删除隐私室自己的记录",

    // 语音条、通话与视频抽帧
    "orbis_voice_note" to "合成可点击语音条",
    "orbis_send_audio" to "发送工作区已有音频文件",
    "text_to_speech" to "请求朗读指定文字",
    "start_voice_call" to "发起主动语音来电",
    "end_voice_call" to "挂断当前语音或视频通话",
    "start_video_call" to "发起主动视频来电",
    "orbis_call_records" to "查询语音/视频通话归档",
    "orbis_call_read" to "阅读已归档通话原文",
    "orbis_incoming_call_records" to "查看主动来电记录与冷却",
    "orbis_video_frame_now" to "视频通话即时抽帧看画面",
    "orbis_video_frames" to "查视频通话临时帧列表",
    "orbis_video_frame_read" to "回看视频通话临时画面",
    "orbis_video_frame_keep" to "将视频画面存进照片墙",
    "orbis_video_inspect" to "对聊天视频按需局部加密抽帧",
    "orbis_screen_peek_now" to "屏幕共享时即时看一帧",

    // 表情、空间、音乐与装扮
    "orbis_stickers" to "查询本机图片表情包库",
    "orbis_sticker_compress" to "快捷压缩图片或动图存进表情库",
    "orbis_kaomoji_list" to "查询本机颜文字库",
    "orbis_kaomoji_add" to "新增本机颜文字条目",
    "orbis_kaomoji_update" to "修改本机颜文字条目",
    "orbis_photo_wall" to "管理照片墙与收藏聊图",
    "orbis_avatar" to "查看构图与按需更换双方头像",
    "orbis_atlas_snapshot" to "截取记忆星图画面给 AI 查看",
    "orbis_shared_space" to "读写共同空间本地动态",
    "orbis_secret_base" to "读写秘密基地番外故事",
    "orbis_music" to "控制星河音乐播放与歌单",
    "orbis_theme" to "编辑与预览 AI 主题装扮",
    "orbis_gallery_list" to "列出格子作品目录",
    "orbis_gallery_read" to "分页读取格子作品正文",
    "orbis_gallery_answers" to "读取格子问卷回答",
    "orbis_gallery_answer_list" to "列出格子问卷回答目录",
    "orbis_gallery_begin" to "新建或开始编辑格子草稿",
    "orbis_gallery_append" to "向格子草稿追加正文",
    "orbis_gallery_patch" to "局部修改格子作品文字",
    "orbis_gallery_publish" to "发布格子作品版本",
    "orbis_gallery_cancel" to "取消未发布的格子草稿",
    "orbis_gallery_delete" to "删除格子作品",
    "orbis_gallery_answer" to "提交格子问卷回答",
    "orbis_gallery_answer_begin" to "开始撰写格子问卷回答",
    "orbis_gallery_answer_publish" to "发布格子问卷回答",

    // 日程、藏书阁、后花园、海龟汤与游戏
    "orbis_schedule_list" to "查询本机课表与日程",
    "orbis_schedule_read" to "读取单条本机日程详情",
    "orbis_schedule_create" to "新建本机课表或日程",
    "orbis_schedule_update" to "修改本机课表或日程",
    "orbis_schedule_delete" to "删除本机课表或日程",
    "orbis_reading_list" to "查询本机藏书阁书目",
    "orbis_reading_read_chapter" to "阅读藏书阁指定章节",
    "orbis_reading_annotate" to "在藏书阁添加阅读批注",
    "orbis_reading_list_annotations" to "查看藏书阁已有批注",
    "orbis_garden_list" to "查询本机后花园目录",
    "orbis_garden_read" to "阅读本机后花园正文",
    "orbis_garden_create" to "写入本机后花园记录",
    "orbis_soup_current" to "查看本机海龟汤当前局面",
    "orbis_soup_ask" to "在海龟汤提交提问建议",
    "orbis_soup_hint" to "在海龟汤提供提示",
    "orbis_soup_submit" to "在海龟汤提交汤底猜测",
    "orbis_soup_reveal" to "在海龟汤揭晓汤底",
    "orbis_games_library" to "查看游戏机 HTML 小游戏库",
    "orbis_games_install" to "安装或更新 HTML 小游戏",
    "orbis_games_delete" to "删除自己写的 HTML 小游戏",
    "orbis_games_records" to "查询游戏机与五子棋战绩",
    "orbis_tabletop_submit" to "在星夜桌游提交本轮行动",
    "orbis_game_record" to "读取桌游归档与待补档原文",
    "orbis_game_archive_submit" to "提交旧桌游对局补档总结",
    "orbis_undercover" to "参与星夜桌游谁是卧底",

    // 群聊与社区
    "orbis_group_list" to "列出已加入的本机多 AI 群",
    "orbis_group_read" to "分页读取本机多 AI 群记录",
    "orbis_community" to "社区好友、群聊与朋友圈",

    // 工作区、压缩包、技能、备份与通用工具
    "workspace_read_file" to "读取工作区文件内容",
    "workspace_write_file" to "写入或新建工作区文件",
    "workspace_edit_file" to "局部修改工作区文件",
    "workspace_request_write_access" to "申请修改单次文件权限",
    "workspace_shell" to "在隔离工作区执行命令",
    "workspace_session" to "管理工作区持续命令行会话",
    "use_skill" to "按需加载已启用技能说明",
    "orbis_skill_register" to "绑定工作区内的技能文件",
    "orbis_zip_read" to "读取聊天中的 ZIP 压缩包",
    "orbis_pdf_read" to "原生读取或高清渲染 PDF 页面",
    "orbis_zip_create" to "打包文本生成聊天 ZIP 文件",
    "orbis_backup" to "配置与执行服务器/目录备份",
    "eval_javascript" to "本地 QuickJS 数学与脚本计算",
    "search_web" to "联网搜索网页资料",
    "scrape_web" to "抓取并读取指定网页正文",
    "clipboard_tool" to "读写手机剪贴板内容",
    "get_time_info" to "获取设备当前真实时间",
    "get_screen_time" to "查询设备应用使用时长",
    "calendar_query" to "查询系统日历日程",
    "calendar_create" to "在系统日历新建提醒日程",

    // 设备、陪伴原生、蓝牙 Toy 与高级通道
    "orbis_device" to "读取设备基础状态与摘要",
    "orbis_phone" to "操作已授权的手机应用界面",
    "orbis_shizuku" to "通过 Shizuku 执行本机命令",
    "orbis_root" to "通过 Root 执行高级命令",
    "toy_bluetooth_status" to "查看蓝牙 Toy 连接状态",
    "toy_bluetooth_set" to "调节蓝牙 Toy 输出档位",
    "toy_bluetooth_stop" to "停止当前蓝牙 Toy 输出",
    "toy_lab" to "操作蓝牙调试台自定义方案",
    "toy_lab_stop" to "停止蓝牙调试台并断开",
    "companion_read_memory" to "读取本机离线陪伴记忆",
    "companion_save_memory" to "保存本机离线陪伴记忆",
    "companion_get_alarms" to "查询应用本机闹钟台账",
    "companion_set_alarm" to "设定一次性手机闹钟",
    "companion_send_notification" to "发送一条手机系统通知",
    "companion_get_anniversary" to "查询本机纪念日与生日",
    "companion_take_screenshot" to "请求截取当前手机屏幕",
    "companion_get_status" to "查询本机陪伴服务状态",
)

/**
 * Returns a short Chinese remark strictly for built-in Orbis local tools.
 * External MCP tools (`mcp__*`), plugins, and unknown tools ALWAYS return `null`.
 */
internal fun orbisLocalToolRemark(toolName: String): String? {
    val normalized = toolName.trim()
    if (normalized.isEmpty()) return null
    if (normalized.startsWith("mcp__", ignoreCase = true)) return null
    if (normalized.startsWith("plugin_", ignoreCase = true)) return null
    return ORBIS_LOCAL_TOOL_REMARKS[normalized]
}
