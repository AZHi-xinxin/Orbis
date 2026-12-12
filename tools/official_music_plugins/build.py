#!/usr/bin/env python3
"""Deterministic optional plugin artifacts. No network, installation, or credentials."""
import argparse
import hashlib
import json
from pathlib import Path

HERE = Path(__file__).resolve().parent


def compact(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"))


def schema(properties=None, required=()):
    return {"type": "object", "properties": properties or {}, "required": list(required), "additionalProperties": False}


def string(**kw):
    return {"type": "string", **kw}


def tool(module, name, description, parameters):
    # Kotlin PluginToolDefinition declaration order; humanOnly=true is non-default.
    return {"name": name, "description": description,
            "code": "return require('" + module + "').run('" + name + "', args, orbis);",
            "parameters": parameters, "humanOnly": True}


def manifest(kind):
    kits = kind == "kits"
    title = "Kits 音色工坊" if kits else "Suno 歌曲创作"
    summary = "读取 Kits 音色，提取人声并转换声音" if kits else "通过 Suno 官方账户连接歌曲创作能力"
    intro = ("可选音乐插件。由人类在页面保存 Kits API Token；歌曲创作中可选择音轨，提交分轨或换声，按任务 ID 查询结果。"
             "Token 仅保存在当前助手的本插件加密存储中，导出包不包含 Token。创建声音仍使用 Kits 官方页面。"
             if kits else
             "可选音乐插件。由人类通过 Suno 官方 OAuth 登录，读取当前账户真实开放的工具和参数。"
             "可从歌曲创作或此页面明确调用所选功能；不预设生成工具名称，不自动轮询或重试任务。")
    # Keep declaration order identical to PluginManifest. @EncodeDefault.NEVER defaults are omitted.
    value = {
        "name": "orbis_kits_voice" if kits else "orbis_suno_music",
        "title": title, "summary": summary, "introduction": intro,
        "code": "return {ok:true,data:{title:" + compact(title) + ",message:" + compact("请打开插件页面配置连接，或从星河音乐的歌曲创作使用。") + "}};",
        "parameters": {"type": "object", "properties": {}},
        "icon": "music", "palette": "mint",
        "permissions": ["network", "secrets", "filesystem.read"] if kits else ["network", "mcp.connection", "mcp.call"],
        "networkHosts": ["arpeggi.io"] if kits else ["api.suno.com", "studio-api-prod.suno.com", "suno.com"],
        "runtimeSeconds": 300,
        "modules": {kind: (HERE / (kind + ".js")).read_text()},
    }
    action = string(enum=["convert", "separate"])
    positive_id = {"type": ["string", "integer"], "description": "服务返回的正整数 ID；大整数使用字符串"}
    value["tools"] = [
        tool(kind, "connection", "检查本插件是否保存 Kits Token，不返回密钥", schema()),
        tool(kind, "configure", "由人类保存 Token；空字符串移除 Token，不向聊天返回密钥", schema({"token": string(format="password", maxLength=4096)}, ["token"])),
        tool(kind, "voices", "完整分页读取 Kits 音色；默认只读取我的音色", schema({"myModels": {"type": "boolean", "default": True}})),
        tool(kind, "create", "单次提交人声分离或换声；name 必须是已放入本插件的音频文件名", schema({
            "action": action, "name": string(minLength=1, maxLength=180), "voiceId": positive_id}, ["action", "name"])),
        tool(kind, "query", "按已知任务 ID 查询现有任务，不重新提交", schema({"action": action, "id": positive_id}, ["action", "id"])),
    ] if kits else [
        tool(kind, "connection", "管理 Suno 官方登录连接或读取实时能力列表", schema({"action": string(enum=["status", "connect", "tools", "disconnect"], default="status")})),
        tool(kind, "call", "调用连接列表中真实存在的功能；只由人类明确提交，不自动重试", schema({
            "name": string(minLength=1, maxLength=200), "arguments": {"type": "object"}}, ["name", "arguments"])),
    ]
    value["pageHtml"] = (HERE / (kind + ".html")).read_text().replace("/*__STYLE__*/", (HERE / "page.css").read_text())
    return value


def build(destination):
    destination.mkdir(parents=True, exist_ok=True)
    receipts = []
    for kind in ("suno", "kits"):
        body = manifest(kind)
        canonical = compact(body).encode()
        package = {"format": "orbis-plugin", "version": 1, "manifest": body}
        raw = (json.dumps(package, ensure_ascii=False, indent=2) + "\n").encode()
        path = destination / (body["name"] + ".orbis-plugin.json")
        path.write_bytes(raw)
        (destination / (body["name"] + ".manifest.canonical.json")).write_bytes(canonical)
        receipts.append({"plugin": body["name"], "file": path.name, "package_sha256": hashlib.sha256(raw).hexdigest(),
                         "manifest_sha256": hashlib.sha256(canonical).hexdigest(), "bytes": len(raw)})
    source_hashes = {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(HERE.iterdir())
                     if p.is_file() and p.suffix in (".py", ".js", ".mjs", ".html", ".css", ".txt")}
    receipt = {"format": "orbis-official-music-plugin-build-v1", "default_installed": False,
               "canonicalization": "PluginManifest declaration order; encodeDefaults=true; NEVER defaults omitted; Kotlin roundtrip hash still requires host verification",
               "packages": receipts, "sources": source_hashes}
    (destination / "manifest.json").write_text(json.dumps(receipt, ensure_ascii=False, indent=2) + "\n")
    (destination / "SHA256SUMS").write_text("".join(r["package_sha256"] + "  " + r["file"] + "\n" for r in receipts))
    return receipt


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    print(json.dumps(build(args.output), ensure_ascii=False, indent=2))
