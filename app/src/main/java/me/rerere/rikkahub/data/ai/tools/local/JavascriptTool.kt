package me.rerere.rikkahub.data.ai.tools.local

import com.whl.quickjs.wrapper.QuickJSContext
import com.whl.quickjs.wrapper.QuickJSObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart

internal fun buildJavascriptTool(): Tool = Tool(
    name = "eval_javascript",
    description = """
        用 QuickJS 引擎执行 JavaScript（ES2020），返回代码最后一个表达式的值。
        小数计算可用 toFixed() 控制精度。
        console 的 log/info/warn/error 输出收集在 logs 字段。
        示例：'1 + 2' 返回3；'const x = 5; x * 2' 返回10。
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("code", buildJsonObject {
                    put("type", "string")
                    put("description", "要执行的 JavaScript 代码")
                })
            },
            required = listOf("code")
        )
    },
    execute = {
        val logs = arrayListOf<String>()
        val context = QuickJSContext.create()
        context.setConsole(object : QuickJSContext.Console {
            override fun log(info: String?) {
                logs.add("[LOG] $info")
            }

            override fun info(info: String?) {
                logs.add("[INFO] $info")
            }

            override fun warn(info: String?) {
                logs.add("[WARN] $info")
            }

            override fun error(info: String?) {
                logs.add("[ERROR] $info")
            }
        })
        val code = it.jsonObject["code"]?.jsonPrimitive?.contentOrNull
        val result = context.evaluate(code)
        val payload = buildJsonObject {
            if (logs.isNotEmpty()) {
                put("logs", JsonPrimitive(logs.joinToString("\n")))
            }
            put(
                key = "result",
                element = when (result) {
                    null -> JsonNull
                    is QuickJSObject -> JsonPrimitive(result.stringify())
                    else -> JsonPrimitive(result.toString())
                }
            )
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)
