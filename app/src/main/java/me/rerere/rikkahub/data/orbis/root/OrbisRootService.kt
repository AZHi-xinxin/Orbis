package me.rerere.rikkahub.data.orbis.root

import android.content.Intent
import android.os.IBinder
import androidx.annotation.Keep
import com.topjohnwu.superuser.ipc.RootService
import me.rerere.rikkahub.data.orbis.shizuku.OrbisShizukuService

/** A bound libsu service, stopped with the app process. No daemon or Android Service entry. */
@Keep
class OrbisRootService : RootService() {
    private lateinit var commands: OrbisShizukuService
    override fun onCreate() { commands = OrbisShizukuService(this) }
    override fun onBind(intent: Intent): IBinder = commands
    override fun onDestroy() { commands.closeCommands() }
}
