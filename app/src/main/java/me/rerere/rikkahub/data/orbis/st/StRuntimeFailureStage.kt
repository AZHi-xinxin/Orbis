package me.rerere.rikkahub.data.orbis.st

/** Only fixed host protocol values are public; never pass through an exception or child output. */
internal object StRuntimeFailureStage {
    private val hints = mapOf(
        "resolve_source" to "定位已登记的源码目录时失败；先核对目录是否仍存在。",
        "load_entry" to "加载这份 ST 的启动入口时失败；先核对发行版本与文件完整性。",
        "load_config" to "读取或校验私有配置时失败；先在本机核对配置，勿发送配置全文或密钥。",
        "check_ports" to "启动前检查端口时失败；先核对是否已有实例占用，勿反复启动。",
        "build_environment" to "准备 ST 子进程环境时失败；先核对发行版本与配置格式。",
        "spawn_stack" to "创建 ST 子进程时失败；先核对本机 Python 和运行环境。",
        "monitor_stack" to "监督已启动的 ST 进程时失败；核对同一实例的状态时序。",
        "publish_ready" to "整理健康检查结果时失败；核对端口配置格式，不能据此认定模型请求失败。",
    )

    fun accept(phase: String, code: String?, stage: String?): String? =
        stage?.takeIf { phase == "failed" && code == "st_start_failed" && it in hints }

    fun hint(stage: String?): String? = hints[stage]
}
