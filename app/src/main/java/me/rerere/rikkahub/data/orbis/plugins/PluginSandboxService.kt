package me.rerere.rikkahub.data.orbis.plugins

import android.app.Service
import android.content.Intent
import android.os.*
import com.whl.quickjs.android.QuickJSLoader
import com.whl.quickjs.wrapper.JSCallFunction
import com.whl.quickjs.wrapper.QuickJSContext
import kotlinx.serialization.json.*
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal object PluginWire {
    const val DESCRIPTOR="org.orbis.personal_plugin.v1"
    const val RUN=IBinder.FIRST_CALL_TRANSACTION
    const val STOP=RUN+1
    const val HOST=RUN+2
    const val DONE=RUN+3
    const val HELLO=RUN+4
    fun call(binder: IBinder, code: Int, payload: String, callback: IBinder?=null): String {
        val data=Parcel.obtain(); val reply=Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR); data.writeString(payload); if(code==RUN) data.writeStrongBinder(callback)
            check(binder.transact(code,data,reply,0)) { "plugin_worker_unavailable" }
            reply.readException(); return reply.readString().orEmpty()
        } finally { data.recycle(); reply.recycle() }
    }
}

/** Isolated UID, no app permissions or data access. Never run this service in the main app process. */
class PluginSandboxService : Service() {
    private val started=AtomicBoolean(false)
    private val timer=Executors.newSingleThreadScheduledExecutor()
    private fun exitWorker() {
        check(Process.myUid()!=applicationInfo.uid) { "plugin_worker_not_isolated" }
        Process.killProcess(Process.myPid())
    }
    override fun onCreate() {
        super.onCreate()
        check(Process.myUid()!=applicationInfo.uid) { "plugin_worker_not_isolated" }
    }
    override fun onBind(intent: Intent?): IBinder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if(code !in setOf(PluginWire.RUN,PluginWire.STOP)) return super.onTransact(code,data,reply,flags)
            data.enforceInterface(PluginWire.DESCRIPTOR)
            val request=data.readString().orEmpty()
            if(code==PluginWire.STOP) { exitWorker(); return true }
            val callback=requireNotNull(data.readStrongBinder())
            check(started.compareAndSet(false,true)) { "plugin_busy" }
            check(request.toByteArray().size<=480*1024) { "plugin_request_size" }
            reply?.writeNoException(); reply?.writeString("accepted")
            Thread({ execute(request,callback) },"orbis-personal-plugin").start()
            return true
        }
    }
    private fun execute(request: String, callback: IBinder) {
        // This independent watchdog can kill native infinite loops; coroutine cancellation alone cannot.
        val payload=pluginJson.parseToJsonElement(request).jsonObject
        val timeout=payload["timeout_ms"]?.jsonPrimitive?.longOrNull?.takeIf { it in 1_000..3_600_000 } ?: PLUGIN_TIMEOUT_MS
        timer.schedule({ exitWorker() },timeout,TimeUnit.MILLISECONDS)
        val logs=StringBuilder()
        var logsOverflow=false
        try {
            PluginWire.call(callback,PluginWire.HELLO,"ready")
            QuickJSLoader.init()
            val code=payload.getValue("code").jsonPrimitive.content
            val arguments=payload.getValue("arguments").toString()
            val modules=payload["modules"] ?: JsonObject(emptyMap())
            QuickJSContext.create().use { js ->
                js.setMemoryLimit(24*1024*1024); js.setMaxStackSize(256*1024)
                fun appendLog(value: String?) {
                    val remaining = (1024 - logs.length).coerceAtLeast(0)
                    val line = value.orEmpty() + "\n"
                    logs.append(line.take(remaining))
                    if (line.length > remaining) logsOverflow = true
                }
                js.setConsole(object : QuickJSContext.Console {
                    override fun log(info: String?)=appendLog(info)
                    override fun info(info: String?)=appendLog(info)
                    override fun warn(info: String?)=appendLog(info)
                    override fun error(info: String?)=appendLog(info)
                })
                js.globalObject.setProperty("__orbisHost",JSCallFunction { args ->
                    val text=args.firstOrNull() as? String ?: error("plugin_host_request_invalid")
                    require(text.toByteArray().size<=96*1024) { "plugin_request_size" }
                    PluginWire.call(callback,PluginWire.HOST,text)
                })
                val wrapper="""
                    (function(nativeCall, input) {
                      'use strict';
                      const parse = JSON.parse, stringify = JSON.stringify;
                      const hostFailures = new WeakMap();
                      const runnerErrors = new WeakMap();
                      const call = (method, params={}) => {
                        const encoded=stringify({method,params});
                        let raw;
                        try {
                          raw=nativeCall(encoded);
                        } catch (bridgeErr) {
                          const msg=bridgeErr instanceof Error ? String(bridgeErr.message || '') : String(bridgeErr);
                          if(bridgeErr && typeof bridgeErr==='object') {
                            if(msg.indexOf('plugin_request_size')>=0) runnerErrors.set(bridgeErr, 'plugin_request_size');
                            else if(msg.indexOf('plugin_host_request_invalid')>=0) runnerErrors.set(bridgeErr, 'plugin_host_request_invalid');
                          }
                          throw bridgeErr;
                        }
                        const result=parse(raw);
                        if(!result.ok) {
                          const code=result.error || 'plugin_host_failed';
                          const err=new Error(code);
                          err.code=code;
                          err.method=result.method || method;
                          if(typeof result.call_index==='number') err.call_index=result.call_index;
                          if(result.call_outcome) err.call_outcome=result.call_outcome;
                          if(result.message) err.reason=result.message;
                          if(result.call_outcome==='not_started') err.execution_performed=false;
                          if(typeof result.call_index==='number') hostFailures.set(err, {index:result.call_index, code});
                          throw err;
                        }
                        return result.value;
                      };
                      delete globalThis.__orbisHost;
                      const orbis=Object.freeze({
                        host:call,
                        chat:Object.freeze({list:()=>call('chat.list',{}),send:p=>call('chat.send',p),result:receipt_id=>call('chat.result',{receipt_id})}),
                        tools:Object.freeze({list:(p={})=>call('tools.list',p),call:(name,args={})=>call('tools.call',{name,arguments:args})}),
                        events:Object.freeze({emit:(event,data={})=>call('events.emit',{event,data})}),
                        secrets:Object.freeze({get:name=>call('secrets.get',{name}),set:(name,value)=>call('secrets.set',{name,value}),remove:name=>call('secrets.remove',{name})}),
                        files:Object.freeze({read:name=>call('files.read',{name}),write:(name,text)=>call('files.write',{name,text}),list:()=>call('files.list'),remove:name=>call('files.remove',{name}),readPage:(name,offset=0,limit=16000)=>call('files.readPage',{name,offset,limit}),append:(name,text)=>call('files.append',{name,text}),stat:name=>call('files.stat',{name}),readBase64:(name,offset=0,limit=49152)=>call('files.readBase64',{name,offset,limit}),writeBase64:(name,base64)=>call('files.writeBase64',{name,base64})}),
                        network:Object.freeze({request:options=>call('network.request',options),github:options=>call('network.github',options),download:options=>call('network.download',options),upload:options=>call('network.upload',options)}),
                        clipboard:Object.freeze({read:()=>call('clipboard.read'),write:text=>call('clipboard.write',{text})}),
                        shell:Object.freeze({run:command=>call('shell.run',{command})}),
                        schedule:Object.freeze({list:(p={})=>call('schedule.list',p),read:id=>call('schedule.read',{id}),add:p=>call('schedule.add',p),update:p=>call('schedule.update',p),delete:p=>call('schedule.delete',p)}),
                        alarm:Object.freeze({set:p=>call('alarm.set',p),cancel:p=>call('alarm.cancel',p),list:(p={})=>call('alarm.list',p)}),
                        notify:Object.freeze({send:message=>call('notify.send',{message})}),
                        wake:(reason,due_at_ms)=>call('wake',due_at_ms===undefined?{reason}:{reason,due_at_ms}),
                        memory:Object.freeze({save:p=>call('memory.save',typeof p==='string'?{body:p}:p),search:p=>call('memory.search',typeof p==='string'?{query:p}:p)}),
                        sentinel:Object.freeze({create:p=>call('sentinel.create',p),read:rule_id=>call('sentinel.read',{rule_id}),pause:rule_id=>call('sentinel.pause',{rule_id}),resume:rule_id=>call('sentinel.resume',{rule_id}),delete:rule_id=>call('sentinel.delete',{rule_id})}),
                        system:Object.freeze({status:()=>call('system.status'),steps:()=>call('system.steps'),weather:()=>call('system.weather'),foreground:()=>call('system.foreground'),sensors:()=>call('system.sensors'),sensor:(type,timeout_ms=2000)=>call('system.sensor',{type,timeout_ms})}),
                        progress:(text,percent)=>call('progress',{text,percent}),
                        phone:Object.freeze({request:p=>call('phone.request',p)}),
                        root:Object.freeze({status:()=>call('root.status',{}),authorize:()=>call('root.authorize',{}),exec:p=>call('root.exec',p),launch:p=>call('root.launch',p||{})}),
                        shizuku:Object.freeze({status:()=>call('shizuku.status',{}),exec:p=>call('shizuku.exec',p),launch:p=>call('shizuku.launch',p||{})}),
                        speech:Object.freeze({speak:text=>call('speech.speak',{text})}),
                        music:Object.freeze({request:p=>call('music.request',p),import:p=>call('music.import',p)}),
                        media:Object.freeze({open:name=>call('media.open',{name})}),
                        browser:Object.freeze({open:url=>call('browser.open',{url})}),
                        jobs:Object.freeze({add:p=>call('jobs.add',p),list:()=>call('jobs.list'),cancel:job_id=>call('jobs.cancel',{job_id})})
                      });
                      const sources=$modules, loaded=Object.create(null);
                      const require=name=>{
                        if(!Object.prototype.hasOwnProperty.call(sources,name)) {
                          const err=new Error('plugin_module_missing');
                          runnerErrors.set(err, 'plugin_module_missing');
                          throw err;
                        }
                        if(Object.prototype.hasOwnProperty.call(loaded,name)) return loaded[name].exports;
                        const module={exports:{}}; loaded[name]=module;
                        new Function('module','exports','require','orbis',sources[name])(module,module.exports,require,orbis);
                        return module.exports;
                      };
                      let result;
                      try {
                        result=(function(args,orbis,require) {
                          $code
                        })(parse(input),orbis,require);
                      } catch (thrown) {
                        const detail=thrown instanceof Error
                          ? String(thrown.name || 'Error') + ': ' + String(thrown.message || '')
                          : String(thrown);
                        if(thrown && typeof thrown==='object' && hostFailures.has(thrown)) {
                          const meta=hostFailures.get(thrown);
                          return stringify({__orbis_sandbox_error:true, source:'host', error_code:meta.code, host_call_index:meta.index, detail});
                        }
                        if(thrown && typeof thrown==='object' && runnerErrors.has(thrown)) {
                          return stringify({__orbis_sandbox_error:true, source:'runner', error_code:runnerErrors.get(thrown), host_call_index:null, detail});
                        }
                        return stringify({__orbis_sandbox_error:true, source:'script', error_code:'plugin_script_error', host_call_index:null, detail});
                      }
                      if(result && typeof result.then==='function') {
                        return stringify({__orbis_sandbox_error:true, source:'runner', error_code:'plugin_async_not_supported', host_call_index:null, detail:'Error: plugin_async_not_supported'});
                      }
                      const output=stringify(result===undefined?null:result);
                      if(output.length>$PLUGIN_OUTPUT_BYTES) {
                        return stringify({__orbis_sandbox_error:true, source:'runner', error_code:'plugin_output_limit', host_call_index:null, detail:'Error: plugin_output_limit'});
                      }
                      return stringify({__orbis_sandbox_error:false, output});
                    })(__orbisHost,${JsonPrimitive(arguments)});
                """.trimIndent()
                val rawEnvelope=js.evaluate(wrapper) as? String ?: """{"__orbis_sandbox_error":false,"output":"null"}"""
                val envelope=pluginJson.parseToJsonElement(rawEnvelope).jsonObject
                if(envelope["__orbis_sandbox_error"]?.jsonPrimitive?.booleanOrNull==true) {
                    val detail=envelope["detail"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val source=envelope["source"]?.jsonPrimitive?.contentOrNull ?: "script"
                    val rawCode=envelope["error_code"]?.jsonPrimitive?.contentOrNull
                    val hostIndex=if(source=="host") envelope["host_call_index"]?.jsonPrimitive?.intOrNull else null
                    val errorCode=when(source) {
                        "host" -> rawCode?.takeIf { it.matches(Regex("(?:plugin|external_chat|event)_[a-z0-9_]{1,100}")) } ?: "plugin_execution_failed"
                        "runner" -> rawCode?.takeIf { it in PLUGIN_RUNNER_ERROR_CODES } ?: "plugin_script_error"
                        else -> "plugin_script_error"
                    }
                    PluginWire.call(callback,PluginWire.DONE,buildJsonObject {
                        put("ok",false); put("error",errorCode); put("error_source",source)
                        put("detail",detail.take(600))
                        put("logs",logs.toString()); put("logs_truncated",logsOverflow)
                        hostIndex?.let { put("host_call_index",it) }
                    }.toString())
                } else {
                    val result=envelope["output"]?.jsonPrimitive?.content ?: "null"
                    check(result.toByteArray().size<=PLUGIN_OUTPUT_BYTES) { "plugin_output_limit" }
                    PluginWire.call(callback,PluginWire.DONE,buildJsonObject {
                        put("ok",true); put("result",pluginJson.parseToJsonElement(result)); put("logs",logs.toString()); put("logs_truncated",logsOverflow)
                    }.toString())
                }
            }
        } catch (failure: Throwable) {
            val runnerCode=if(failure is IllegalStateException || failure is IllegalArgumentException)
                failure.message?.takeIf { it in PLUGIN_RUNNER_ERROR_CODES } else null
            val errorCode=runnerCode ?: "plugin_script_error"
            val source=if(runnerCode!=null) "runner" else "script"
            runCatching { PluginWire.call(callback,PluginWire.DONE,buildJsonObject {
                put("ok",false); put("error",errorCode); put("error_source",source)
                put("detail",failure.message.orEmpty().take(600))
                put("logs",logs.toString()); put("logs_truncated",logsOverflow)
            }.toString()) }
        } finally { exitWorker() }
    }
    override fun onDestroy() { timer.shutdownNow(); super.onDestroy(); exitWorker() }
}
