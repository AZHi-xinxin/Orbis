package com.lover.connect

import org.json.JSONArray
import org.json.JSONObject

/** Persisted history may carry these names, but new tool catalogs use Orbis names only. */
fun canonicalCompanionToolName(name: String): String = when (name) {
    "get_l_service_status" -> "get_runtime_status"
    "focus_rikka" -> "focus_orbis"
    "redirect_to_rikka" -> "redirect_to_orbis"
    else -> name
}

/** Single schema source for the legacy MCP and native host. No runtime access. */
object CompanionToolCatalog {
    /** Native write tools gated strictly behind Orbis native HostToolApproval, never exposed over legacy MCP. */
    val NATIVE_ONLY_WRITE_TOOLS: Set<String> = setOf("set_anniversary")

    fun isLegacyMcpToolAllowed(name: String): Boolean =
        canonicalCompanionToolName(name) !in NATIVE_ONLY_WRITE_TOOLS

    fun legacyMcpJson(): JSONArray {
        val all = json()
        return JSONArray().apply {
            for (i in 0 until all.length()) {
                val item = all.getJSONObject(i)
                if (isLegacyMcpToolAllowed(item.getString("name"))) put(item)
            }
        }
    }

    fun json(): JSONArray = JSONArray().apply {
        put(JSONObject().apply {
            put("name", "get_battery")
            put("description", "获取电池状态")
            put("inputSchema", JSONObject().apply { put("type", "object"); put("properties", JSONObject()) })
        })
        put(JSONObject().apply {
            put("name", "get_anniversary")
            put("description", "查询本机纪念日，与人类界面同口径；action=help读取计日、年度重复及界面设置说明。正计时从第1天累计；年度重复仅倒计时生效，当天0天，2月29日非闰年按2月28日。")
            put("inputSchema", JSONObject().apply {
                put("type", "object")
                put("properties", JSONObject().put("action", JSONObject().apply {
                    put("type", "string"); put("enum", JSONArray(listOf("list", "help")))
                    put("description", "默认list查询；help读取使用说明")
                }))
            })
        })
        put(JSONObject().apply {
            put("name", "set_anniversary")
            put("description", "新增或修改本机纪念日与设置（同名同日期保存会更新该条，省略字段保持原值；不支持删除，删除请由人类在界面操作）。支持正计时 countup / 倒计时 countdown、每年重复 repeat_yearly、提前提醒天数 reminder_days（如 [7,1,0]，传 [] 清除）及置顶 pinned（最多 3 个）。服务关闭也可用；需经工具审批。")
            put("inputSchema", JSONObject().apply {
                put("type", "object")
                put("properties", JSONObject().apply {
                    put("name", JSONObject().apply {
                        put("type", "string"); put("maxLength", 200)
                        put("description", "纪念日名称（1-200 字符；同名同日期会更新已有条目）")
                    })
                    put("date", JSONObject().apply {
                        put("type", "string"); put("maxLength", 32)
                        put("description", "公历日期 YYYY-MM-DD（如 2026-07-10）")
                    })
                    put("type", JSONObject().apply {
                        put("type", "string"); put("enum", JSONArray(listOf("countup", "countdown")))
                        put("description", "计日模式：countup 正计时 / countdown 倒计时（新增默认 countdown，修改省略保持原值）")
                    })
                    put("repeat_yearly", JSONObject().apply {
                        put("type", "boolean")
                        put("description", "是否每年重复（仅 countdown 生效；新增默认 false，修改省略保持原值）")
                    })
                    put("reminder_days", JSONObject().apply {
                        put("type", "array")
                        put("maxItems", ANNIVERSARY_REMINDER_MAX_COUNT)
                        put("items", JSONObject().apply {
                            put("type", "integer"); put("minimum", 0); put("maximum", 365)
                        })
                        put("description", "提前提醒天数列表（0-365 整数，最多 12 个；0 表示当天，如 [7,1,0]；传 [] 关闭提醒，省略保持原值）")
                    })
                    put("pinned", JSONObject().apply {
                        put("type", "boolean")
                        put("description", "是否置顶展示（最多 3 个；修改省略保持原值）")
                    })
                })
                put("required", JSONArray(listOf("name", "date")))
            })
        })
        put(JSONObject().apply {
            put("name", "get_weather")
            put("description", "查询人类已保存城市的天气；未配置时返回设置入口。")
            put("inputSchema", JSONObject().apply { put("type", "object"); put("properties", JSONObject()) })
        })
        put(JSONObject().apply {
            put("name", "get_steps")
            put("description", "获取今日步数")
            put("inputSchema", JSONObject().apply { put("type", "object"); put("properties", JSONObject()) })
        })
        put(JSONObject().apply {
            put("name", "send_notification")
            put("description", "推送通知")
            put("inputSchema", JSONObject().apply {
                put("type", "object")
                put("properties", JSONObject().apply {
                    put("message", JSONObject().apply { put("type", "string"); put("description", "消息内容") })
                })
                put("required", JSONArray().apply { put("message") })
            })
        })
        put(JSONObject().apply {
            put("name", "save_memory")
            put("description", "保存一条记忆到本地记忆库")
            put("inputSchema", JSONObject().apply {
                put("type", "object")
                put("properties", JSONObject().apply {
                    put("key", JSONObject().apply { put("type", "string"); put("description", "记忆的键名") })
                    put("value", JSONObject().apply { put("type", "string"); put("description", "记忆的内容") })
                })
                put("required", JSONArray().apply { put("key"); put("value") })
            })
        })
        put(JSONObject().apply {
            put("name", "read_memory")
            put("description", "读取本地记忆库，不传key返回全部")
            put("inputSchema", JSONObject().apply {
                put("type", "object")
                put("properties", JSONObject().apply {
                    put("key", JSONObject().apply { put("type", "string"); put("description", "要查询的键名，不传则返回全部") })
                })
            })
        })
        put(JSONObject().apply {
            put("name", "set_alarm")
            put("description", "设置本应用的一次性闹钟；当天该时间已过则设到次日。同一 HH:mm 再次设置会替换原闹钟。查看返回的完整日期和调度回执；核验请用 get_alarms。")
            put("inputSchema", JSONObject().apply {
                put("type", "object")
                put("properties", JSONObject().apply {
                    put("hour", JSONObject().apply { put("type", "integer"); put("description", "小时（0-23）") })
                    put("minute", JSONObject().apply { put("type", "integer"); put("description", "分钟（0-59）") })
                    put("message", JSONObject().apply { put("type", "string"); put("maxLength", 4096); put("description", "闹钟备注（可选，最多 4096 字符）") })
                })
                put("required", JSONArray().apply { put("hour"); put("minute") })
            })
        })
        put(JSONObject().apply {
            put("name", "cancel_alarm")
            put("description", "按 HH:mm 取消本应用对应的一次性闹钟。读取返回的完整日期和取消回执。")
            put("inputSchema", JSONObject().apply {
                put("type", "object")
                put("properties", JSONObject().apply {
                    put("hour", JSONObject().apply { put("type", "integer"); put("description", "小时（0-23）") })
                    put("minute", JSONObject().apply { put("type", "integer"); put("description", "分钟（0-59）") })
                })
                put("required", JSONArray().apply { put("hour"); put("minute") })
            })
        })
        put(JSONObject().apply {
            put("name", "get_alarms")
            put("description", "只读查询本应用闹钟台账及最近触发、停止回执。旧版记录可能不齐。服务关闭也可查询。")
            put("inputSchema", JSONObject().apply {
                put("type", "object")
                put("properties", JSONObject().apply {
                    put("include_history", JSONObject().apply {
                        put("type", "boolean"); put("default", true)
                        put("description", "是否包含最近触发、停止、取消等历史回执，默认 true")
                    })
                    put("limit", JSONObject().apply {
                        put("type", "integer"); put("minimum", 1); put("maximum", 100); put("default", 30)
                        put("description", "返回条数上限，默认 30，最多 100")
                    })
                    put("offset", JSONObject().apply {
                        put("type", "integer"); put("minimum", 0); put("maximum", 10000); put("default", 0)
                        put("description", "分页起点，默认 0；用返回的 next_offset 继续读取，null 表示末页")
                    })
                })
            })
        })
        put(JSONObject().apply {
            put("name", "lock_screen")
            put("description", "锁定屏幕。若人类在「设备控制」预设了宽限倒计时或本次传入 grace_seconds，则先发送可随时取消的晚安倒计时通知（人类可一键取消或立即锁屏）；AI 无法缩短人类预设的宽限秒数。")
            put("inputSchema", JSONObject().apply {
                put("type", "object")
                put("properties", JSONObject().apply {
                    put("grace_seconds", JSONObject().apply {
                        put("type", "integer")
                        put("minimum", 0)
                        put("maximum", LOCK_SCREEN_MAX_GRACE_SECONDS)
                        put("description", "可选：请求宽限倒计时秒数（0–300）。实际宽限秒数取人类预设与本参数的较大值。")
                    })
                    put("message", JSONObject().apply {
                        put("type", "string")
                        put("maxLength", 80)
                        put("description", "可选：晚安或温柔提醒文案（最多 80 字），仅在宽限倒计时通知中展示。")
                    })
                    put("return_home", JSONObject().apply {
                        put("type", "boolean")
                        put("description", "可选：宽限倒计时开始前是否温柔返回桌面（仅在人类开启对应开关且无障碍已授权时生效）。")
                    })
                })
            })
        })
        put(JSONObject().apply {
            put("name", "play_music")
            put("description", "播放音乐（通过QQ音乐或网易云）")
            put("inputSchema", JSONObject().apply {
                put("type", "object")
                put("properties", JSONObject().apply {
                    put("query", JSONObject().apply { put("type", "string"); put("description", "歌曲名或歌手名") })
                    put("platform", JSONObject().apply { put("type", "string"); put("description", "平台：qq/netease/auto（默认auto）") })
                })
                put("required", JSONArray().apply { put("query") })
            })
        })
        put(JSONObject().apply {
            put("name", "get_now_playing")
            put("description", "获取当前正在播放的音乐")
            put("inputSchema", JSONObject().apply { put("type", "object"); put("properties", JSONObject()) })
        })

        put(JSONObject().apply {
            put("name", "take_screenshot")
            put("description", "立刻截屏并分析当前屏幕内容")
            put("inputSchema", JSONObject().apply { put("type", "object"); put("properties", JSONObject()) })
        })
        put(JSONObject().apply {
            put("name", "lock_app")
            put("description", "在支持的Android设备上锁定娱乐应用，包括OPPO；Vivo使用被动兼容模式。")
            put("inputSchema", JSONObject().apply {
                put("type", "object")
                put("properties", JSONObject().apply {
                    put("package_name", JSONObject().apply { put("type", "string") })
                    put("duration_minutes", JSONObject().apply { put("type", "integer"); put("minimum", 0); put("maximum", 10080) })
                    put("lock_message", JSONObject().apply { put("type", "string"); put("maxLength", 80) })
                    put("show_overlay", JSONObject().apply { put("type", "boolean"); put("default", true) })
                })
                put("required", JSONArray().apply { put("package_name") })
            })
        })
        put(JSONObject().apply {
            put("name", "unlock_app")
            put("description", "按应用包名解锁。Vivo被动兼容模式下清除旧锁定列表项。")
            put("inputSchema", JSONObject().apply {
                put("type", "object")
                put("properties", JSONObject().apply { put("package_name", JSONObject().apply { put("type", "string") }) })
                put("required", JSONArray().apply { put("package_name") })
            })
        })
        put(JSONObject().apply {
            put("name", "focus_orbis")
            put("description", "配置指定娱乐应用的持续返回 Orbis 规则。切换依赖后续无障碍窗口事件。要立即返回当前聊天请用 orbis_return_to_chat。Vivo使用被动兼容模式。")
            put("inputSchema", JSONObject().apply {
                put("type", "object")
                put("properties", JSONObject().apply {
                    put("enabled", JSONObject().apply { put("type", "boolean") })
                    put("package_names", JSONObject().apply { put("type", "array"); put("items", JSONObject().apply { put("type", "string") }) })
                })
                put("required", JSONArray().apply { put("enabled"); put("package_names") })
            })
        })
        put(JSONObject().apply {
            put("name", "redirect_to_orbis")
            put("description", "配置指定应用在 HH:mm-HH:mm 时间段返回 Orbis 的规则。空列表关闭。要立即返回当前聊天请用 orbis_return_to_chat。Vivo使用被动兼容模式。")
            put("inputSchema", JSONObject().apply {
                put("type", "object")
                put("properties", JSONObject().apply {
                    put("package_names", JSONObject().apply { put("type", "array"); put("items", JSONObject().apply { put("type", "string") }) })
                    put("time_window", JSONObject().apply { put("type", "string") })
                })
                put("required", JSONArray().apply { put("package_names"); put("time_window") })
            })
        })
        put(JSONObject().apply {
            put("name", "list_locked_apps")
            put("description", "列出陪伴功能锁定的应用；Vivo被动兼容模式下返回旧配置项。")
            put("inputSchema", JSONObject().apply { put("type", "object"); put("properties", JSONObject()) })
        })
        put(JSONObject().apply {
            put("name", "read_eyes_log")
            put("description", "读取 Orbis 本机观察日记")
            put("inputSchema", JSONObject().apply {
                put("type", "object")
                put("properties", JSONObject().apply {
                    put("lines", JSONObject().apply { put("type", "integer"); put("description", "读取行数，默认20") })
                })
            })
        })
        put(JSONObject().apply {
            put("name", "get_runtime_status")
            put("description", "读取Orbis陪伴服务与无障碍服务的运行诊断。")
            put("inputSchema", JSONObject().apply { put("type", "object"); put("properties", JSONObject()) })
        })
        put(JSONObject().apply {
            put("name", "configure_sentinel")
            put("description", "配置Orbis陪伴哨兵端点，Token保存在本机。")
            put("inputSchema", JSONObject().apply {
                put("type", "object")
                put("properties", JSONObject().apply {
                    put("url", JSONObject().apply { put("type", "string") })
                    put("token", JSONObject().apply { put("type", "string") })
                    put("enabled", JSONObject().apply { put("type", "boolean") })
                })
                put("required", JSONArray().apply { put("url"); put("token"); put("enabled") })
            })
        })
        put(JSONObject().apply {
            put("name", "test_sentinel")
            put("description", "通过已配置的Orbis陪伴哨兵发送一条手动测试事件。")
            put("inputSchema", JSONObject().apply { put("type", "object"); put("properties", JSONObject()) })
        })
        put(JSONObject().apply {
            put("name", "get_location_safety_status")
            put("description", "读取Orbis陪伴安全状态概要。")
            put("inputSchema", JSONObject().apply { put("type", "object"); put("properties", JSONObject()) })
        })
        put(JSONObject().apply {
            put("name", "get_device_context")
            put("description", "读取结构化的短时设备情境快照，包含设备事实和推测字段。")
            put("inputSchema", JSONObject().apply { put("type", "object"); put("properties", JSONObject()) })
        })
        put(JSONObject().apply {
            put("name", "get_recent_context_events")
            put("description", "读取最近的本机设备情境变化，最多50条、保留24小时。")
            put("inputSchema", JSONObject().apply {
                put("type", "object")
                put("properties", JSONObject().apply {
                    put("limit", JSONObject().apply {
                        put("type", "integer")
                        put("minimum", 1)
                        put("maximum", 50)
                        put("default", 20)
                    })
                })
            })
        })
        put(JSONObject().apply {
            put("name", "get_context_capabilities")
            put("description", "读取设备情境的传感器、隐私开关、保留时长与投递通道能力。")
            put("inputSchema", JSONObject().apply { put("type", "object"); put("properties", JSONObject()) })
        })
    }
}
