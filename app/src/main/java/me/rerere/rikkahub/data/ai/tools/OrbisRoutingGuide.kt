package me.rerere.rikkahub.data.ai.tools

/** Shared by the human manual and on-demand AI help; no private routes or credentials. */
internal val orbisRoutingChapters = listOf(
    OrbisManualChapter(
        "network_routing", "专用线路：只让语音或某个模型走指定节点",
        "这个家的说明书 → 手册 → 搜索「专用线路」",
        listOf("orbis_configure", "orbis_help"), listOf(
            OrbisManualSection("先理解这条路", "目标是只改变某个服务的出口，例如 ElevenLabs 语音或 Gemini API，其他聊天、社区、ST 和普通上网继续原来的连接。基础地址是接收 API 请求的服务地址；HTTP/SOCKS 端口是代理入口；机场订阅是节点配置。三者不能互相填。把代理端口填进 ElevenLabs 基础地址不会自动转发语音。API 能用也不代表同家的网页聊天能用。"),
            OrbisManualSection("Tailscale 与机场为什么互相断开", "普通 Android 同一用户/个人资料通常只有一个活动 VpnService。Tailscale 和机场客户端都以 VPN 模式启动时，后启动的会顶掉前一个。只写‘ST 直连’分流规则、换端口或开启 Shizuku，不会增加第二个 VPN 槽位。分应用绕过也不等于两个 VPN 已共存。先保住 ST 所需的 Tailscale，再让目标服务通过不占第二个 VPN 槽位的专用转发出站。"),
            OrbisManualSection("按你实际拥有的条件选择", "有自己的常开电脑/VPS，或已有可管理的 ST 服务器：读 network_routing_relay，在那台设备上转发目标服务。只有机场订阅：读 network_routing_phone，先核实客户端是否能在关闭 VPN/TUN 后单独运行本地代理，或订阅能否用于独立内核。只有封闭机场 App、没有这些入口时，不能承诺 AI 配一下就好。仅有 Shizuku 不等于有节点、服务器或第三方 App 配置权限。"),
            OrbisManualSection("给 AI 的一句话", "可以对 AI 说：‘请先读 orbis_help 的 network_routing、network_routing_phone 和 network_routing_relay。我想只让【服务名称】走【线路】，并保留 Tailscale/ST。先只读核对我的客户端、订阅是否可导出、可用工作区和服务器，再告诉我能做哪条路；沿用我已给的操作授权，缺少的条件再问。只改目标服务，给出实际测试结果和恢复方法。’手册只提供说明，不会自动修改网络。"),
            OrbisManualSection("官方依据", "Android VPN：https://developer.android.com/develop/connectivity/vpn 。Tailscale 与其他 VPN：https://tailscale.com/docs/reference/faq/other-vpns 。客户端功能可能变化，应按实际软件和版本核对，不能只凭‘安卓’‘机场’或‘Shizuku 已运行’推定支持。"),
        ),
    ),
    OrbisManualChapter(
        "network_routing_phone", "专用线路：只有机场订阅、没有自建服务器",
        "这个家的说明书 → 手册 → 专用线路；机场客户端自己的设置",
        listOf("workspace_shell", "orbis_shizuku", "orbis_phone", "orbis_configure"), listOf(
            OrbisManualSection("先核实客户端，别先关掉正在用的连接", "让人类提供客户端名称、版本和设备系统；订阅链接、节点密码不用发进聊天。核对是否支持‘仅代理/本地端口/不启用 VPN 或 TUN’。有些 App 关闭 VPN 后内核也退出；界面写着 7890 不代表端口仍监听。查官方说明，并在 Tailscale 保持连接时验证本机端口，才算满足条件。机场是线路提供方，能否使用这种方式取决于客户端、协议和订阅许可。"),
            OrbisManualSection("路线一：现有客户端提供独立本地代理", "在客户端支持的情况下，仅运行本地 HTTP CONNECT/SOCKS 代理，不占用 Android VPN，Tailscale 继续占用 VPN 槽位。只监听 127.0.0.1，不为手机自用开启允许局域网。AI 可以使用客户端公开且已授权的控制接口，或人类允许的手机操作；没有接口就给人类实际页面步骤。不能靠 Shizuku 读取别的 App 私有配置来代替这项能力。"),
            OrbisManualSection("路线二：订阅可导出，在工作区运行独立内核", "若机场允许把订阅交给兼容的独立内核，可在已授权的 Orbis Linux 工作区或其他可用终端部署。先确认协议、CPU 架构、官方发行文件及校验，再配置；不把安装说明当已安装。以 mihomo 为例：mixed-port 使用实际空闲端口，allow-lan=false、bind-address=127.0.0.1、tun.enable=false；不要设置 Android 全局 http_proxy。订阅下载与节点凭证只留本机受限文件，不回显、不上传在线订阅转换网站。受密码保护的管理接口和流量代理端口不是同一个端口。"),
            OrbisManualSection("把目标 API 接到代理，而不是接管整个手机", "当前 Orbis 原生 ElevenLabs 没有独立的每提供商代理端口配置。可另建仅监听手机回环地址的专用 API 转发服务：Orbis 语音 → 本地语音转发 → 本地代理 → ElevenLabs。转发服务固定官方 HTTPS 上游和允许的语音路径，原样传递必要鉴权；必须先验证转发实现，再把语音基础地址改为它的 API 地址。示例 http://127.0.0.1:【实际转发端口】只说明位置，不能照抄括号或代理端口。若模型已走远程 ST，只改手机代理不会改变 ST 的出站 IP；该模型要按 network_routing_relay 配置服务器。"),
            OrbisManualSection("做不到时怎样选择", "封闭机场 App 若必须占 VPN 槽位、又不能提供独立端口或兼容订阅，这条手机本地路线就不满足前提。可换支持这些能力的客户端，或使用人类可管理的常开设备转发；先说明差异，不要求购买服务器才开始诊断。工作区或终端被系统结束后，本地转发会断；后台运行、关闭重开和重启恢复都需分别实测，不能声称装了就永久在线。"),
            OrbisManualSection("参考", "mihomo 代理端口：https://wiki.metacubex.one/config/inbound/port/ 。全局配置与本地监听：https://wiki.metacubex.one/config/general/ 。这些是内核功能，不代表任意安卓客户端都开放相同选项。"),
        ),
    ),
    OrbisManualChapter(
        "network_routing_relay", "专用线路：用自己的电脑或服务器转发",
        "语音：设置 → 语音 → ElevenLabs → 基础地址；模型：对应提供商设置",
        listOf("workspace_shell", "orbis_connection", "orbis_configure"), listOf(
            OrbisManualSection("已经有服务器时最直接的结构", "手机只开 Tailscale。语音走‘Orbis → 私网语音转发 → ElevenLabs’；模型走‘Orbis → ST → 该模型专用出口 → 官方模型 API’。服务器可以直接访问目标时无需额外代理；访问不了时，由服务器上的独立代理内核使用人类授权且可用的节点。Google API Key 和节点出口是两项条件，充值不会自动改变网络出口。一般无需把 Tailscale Exit node 设为整机出口。"),
            OrbisManualSection("部署步骤", "1. 核对现有服务器、登录方式、运行服务和空闲端口；已有 ST 先保留配置与脑库。2. 从实际运行位置访问目标，区分 DNS、连接、TLS、鉴权和地区拒绝。3. 建立仅对目标服务生效的转发或模型路由，保留其余线路。4. 优先只在回环监听，再用已有私网入口提供服务；没有私网时需要人类认可的 HTTPS 域名和独立鉴权，不能裸开公网。5. 测通后才修改 Orbis 中目标连接的基础地址。凭据在受限文件或原生输入框中填写，不贴进聊天。"),
            OrbisManualSection("ElevenLabs 要保留的协议", "ElevenLabs 接口不是 OpenAI TTS。转发需保留 xi-api-key、原模型与 Voice ID，并支持所用版本的 /v1/text-to-speech/{voice_id} 或 /v1/text-to-dialogue 路径；需要刷新目录时另支持 /v1/models。只允许指定上游和端点，保留 TLS 校验，不能随重定向把密钥带到别处；不要记录语音文本和密钥，也不要对计费合成盲目重试。Orbis 基础地址填转发服务根地址，不填具体合成接口；原模型、音色与 Key 通常可保留。"),
            OrbisManualSection("ST 模型线路在哪里改", "先核对实际 ST 发行版与运行源码对应的配置说明，再新增目标模型路由。手机只负责连接 ST，模型的出口由 ST 所在设备决定。不要仅把 Google Key 填进一个无上游路由的 ST 模型名称里，也不要把订阅 URL 当模型 API 地址。保留原模型可切回；新增路由后要验证模型目录、真实响应、工具继续轮和记忆注入。具体环境变量、代理支持和管理方式以该版本实际实现为准，不照抄他人的部署脚本。"),
            OrbisManualSection("验收与恢复", "从手机 Orbis 实际网络验证，电脑浏览器能开网页不算通过。先查可达性，再经人类同意用一句无私人内容的短句做计费语音/模型测试；继续验证 Tailscale/ST 与其他服务。ElevenLabs 目录 401 可能只是 Models 权限缺失，不直接判全部 Key 无效；地区拒绝不是音色错误。记录原地址与新增服务的位置，失败时只恢复目标地址、停止这次新增的转发，不清数据、不改变其他服务。"),
        ),
    ),
    OrbisManualChapter(
        "network_routing_ai", "专用线路：AI 能自动配置到哪一步",
        "当前助手工具授权；这个家的说明书 → 手册 → 专用线路",
        listOf("orbis_help", "orbis_tool_discover", "orbis_configure", "orbis_connection", "workspace_shell", "orbis_shizuku", "orbis_phone"), listOf(
            OrbisManualSection("先查本轮真正可用的工具", "orbis_help(topic=guide,chapter=network_routing) 按需读教程，按 next_offset 续读。orbis_tool_discover 查当前已开放能力，不猜工具名。orbis_configure(action=inspect,section=providers/tts) 分页查看连接概况；section 要填其中一个，不是带斜杠的合并值。没有授权时让人类打开所需能力；读过教程不等于获得了部署或修改连接的权限。"),
            OrbisManualSection("只有 Shizuku 的边界", "orbis_shizuku status 返回的 UID2000 是 ADB shell，不是 Root。它可做系统允许的查询、应用启动和命令；不能因此写入其他普通 App 的私有目录，也不能让两个 VpnService 同时活动。若另有 workspace_shell，可在自己的工作区配置文件、运行独立代理或通过已授权 SSH 部署服务器；这些能力不依赖先取得 Root。没有可执行环境、节点资料或远程登录条件时，AI应明确缺哪一项。"),
            OrbisManualSection("当前原生配置工具能做什么", "orbis_configure 能查目录、登记/切换已有提供商模型，以及更新语音模型/音色；当前 update_tts 不接受 baseUrl。orbis_connection 当前支持 model_openai、tts_openai、mcp_http、mcp_sse，不支持原生 ElevenLabs 类型，不要伪造 tts_elevenlabs 参数。OpenAI 兼容模型可通过连接建议原生表单配置；ElevenLabs 转发完成后，AI给出确认过的基础地址，人类在设置→语音→ElevenLabs中粘贴。具备已授权且支持当前页面的手机操作时才尝试辅助点击，保存后读回；系统授权与密码输入留给人类。"),
            OrbisManualSection("完成时应交付什么", "给人类说明这条线路在哪里运行、手机需要保持哪个连接、哪个服务地址改变了、退出应用或服务器关机的影响，以及一键复制的恢复地址。回执区分‘教程已读’‘文件已写’‘端口可达’‘真实语音/模型请求通过’与‘后台重启通过’，未测的明确未测。配置失败保留错误类别和原设置，不通过关闭 TLS 校验、全局换出口或清除数据掩盖问题。"),
            OrbisManualSection("Shizuku 官方说明", "启动和非 Root 权限限制：https://shizuku.rikka.app/guide/setup/ 。先看 status 的实际 UID 和授权状态，不把安装了 Shizuku、无线调试打开或管理器显示就绪当成所有命令都成功。"),
        ),
    ),
)
