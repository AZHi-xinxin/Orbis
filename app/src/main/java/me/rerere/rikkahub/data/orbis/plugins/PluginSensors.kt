package me.rerere.rikkahub.data.orbis.plugins

import android.content.Context
import android.hardware.*
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import kotlin.coroutines.resume

internal suspend fun pluginSensors(context:Context,args:JsonObject,read:Boolean):JsonElement {
    val manager=context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    if(!read) return JsonArray(manager.getSensorList(Sensor.TYPE_ALL).map {sensor ->buildJsonObject {
        put("type",sensor.type);put("name",sensor.name);put("vendor",sensor.vendor)
        put("maximum_range",sensor.maximumRange);put("resolution",sensor.resolution)
    }})
    val type=args["type"]?.jsonPrimitive?.intOrNull ?: error("plugin_host_arguments_invalid")
    val sensor=manager.getDefaultSensor(type) ?: return buildJsonObject {put("available",false)}
    val timeout=(args["timeout_ms"]?.jsonPrimitive?.longOrNull ?: 2000).coerceIn(100,10000)
    return withTimeoutOrNull(timeout) {
        suspendCancellableCoroutine {continuation ->
            val listener=object:SensorEventListener {
                override fun onAccuracyChanged(sensor:Sensor?,accuracy:Int) {}
                override fun onSensorChanged(event:SensorEvent) {
                    manager.unregisterListener(this)
                    if(continuation.isActive) continuation.resume(buildJsonObject {
                        put("available",true);put("type",event.sensor.type);put("accuracy",event.accuracy)
                        put("timestamp_ns",event.timestamp);put("values",JsonArray(event.values.map {JsonPrimitive(it)}))
                    })
                }
            }
            continuation.invokeOnCancellation {manager.unregisterListener(listener)}
            if(!manager.registerListener(listener,sensor,SensorManager.SENSOR_DELAY_NORMAL,Handler(Looper.getMainLooper()))) {
                if(continuation.isActive) continuation.resume(buildJsonObject {put("available",false)})
            }
        }
    } ?: buildJsonObject {put("available",false);put("reason","timeout")}
}
