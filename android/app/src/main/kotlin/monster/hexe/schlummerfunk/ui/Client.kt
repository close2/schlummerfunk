package monster.hexe.schlummerfunk.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import android.view.Surface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.builtins.ListSerializer
import monster.hexe.schlummerfunk.IMonitor
import monster.hexe.schlummerfunk.IMonitorListener
import monster.hexe.schlummerfunk.common.AppJson
import monster.hexe.schlummerfunk.common.Command
import monster.hexe.schlummerfunk.common.LogEntry
import monster.hexe.schlummerfunk.common.UiState
import monster.hexe.schlummerfunk.monitor.MonitorService

/** The user interface's connection to the monitoring process. */
class Client(private val context: Context) {
    private val mutable = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = mutable
    @Volatile private var monitor: IMonitor? = null
    private val waiting = mutableListOf<Command>()

    private val listener = object : IMonitorListener.Stub() {
        override fun onState(json: String) {
            mutable.value = AppJson.decodeFromString(UiState.serializer(), json)
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val m = IMonitor.Stub.asInterface(binder)
            monitor = m
            call { it.register(listener) }
            waiting.forEach(::send)
            waiting.clear()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            monitor = null // Android binds again by itself
            mutable.value = mutable.value.copy(running = false)
        }
    }

    fun bind() {
        context.bindService(Intent(context, MonitorService::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    fun unbind() {
        call { it.unregister(listener) }
        monitor = null
        context.unbindService(connection)
    }

    private fun <T> call(block: (IMonitor) -> T): T? = try {
        monitor?.let(block)
    } catch (_: RemoteException) {
        null
    }

    fun send(command: Command) {
        if (monitor == null) waiting += command
        else call { it.command(AppJson.encodeToString(Command.serializer(), command)) }
    }

    fun setSurface(id: String, surface: Surface?) { call { it.setVideoSurface(id, surface) } }

    fun log(): List<LogEntry> = call { AppJson.decodeFromString(ListSerializer(LogEntry.serializer()), it.readLog()) }.orEmpty()
}
