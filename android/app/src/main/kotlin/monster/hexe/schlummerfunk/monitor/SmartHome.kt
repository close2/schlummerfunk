package monster.hexe.schlummerfunk.monitor

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import monster.hexe.schlummerfunk.common.Home
import monster.hexe.schlummerfunk.common.UiState
import monster.hexe.schlummerfunk.protocol.AlarmReason
import monster.hexe.schlummerfunk.protocol.Broker
import monster.hexe.schlummerfunk.protocol.Crypto
import monster.hexe.schlummerfunk.protocol.HomeAssistant
import monster.hexe.schlummerfunk.protocol.HomeEvents
import monster.hexe.schlummerfunk.protocol.HomeState
import monster.hexe.schlummerfunk.protocol.LinkHealth
import monster.hexe.schlummerfunk.protocol.Mqtt
import monster.hexe.schlummerfunk.protocol.Role
import monster.hexe.schlummerfunk.protocol.Webhook

/** Tells a smart home what happens, if the user wants that. Nothing here may disturb the monitoring. Used on the monitor thread only. */
class SmartHome(private val scope: CoroutineScope, private val store: Store, private val changed: () -> Unit) {
    private var settings = Home()
    private var mqtt: Mqtt? = null
    private var known = emptyMap<String, HomeState>()
    private var last: Job? = null
    private var waiting = 0

    var broker: Mqtt.State? = null
        private set
    /** Whether the latest message has arrived. */
    var webhook: Boolean? = null
        private set

    private val phone get() = store.data.settings.deviceName

    /** Null: this phone is not monitoring. */
    fun update(state: UiState?) {
        val wanted = store.data.settings.home.takeIf { it.on } ?: Home()
        if (wanted != settings || state == null) {
            if (wanted.broker != settings.broker || wanted.user != settings.user || wanted.password != settings.password || state == null) {
                mqtt?.close()
                mqtt = null
                if (broker != null) { broker = null; changed() }
            }
            settings = wanted
            if (!wanted.on) known = emptyMap()
        }
        if (state == null) {
            known.values.forEach { post("stopped", it.copy(listening = false)) }
            known = emptyMap()
            return
        }
        if (!settings.on) return
        if (store.data.homeId.isEmpty()) store.update { it.copy(homeId = Crypto.randomId()) }
        val now = states(state).associateBy { it.id }
        val fresh = mqtt == null
        val connection = mqtt ?: Broker.parse(settings.broker)?.let(::connect)
        for ((id, new) in now) {
            val old = known[id]
            if (old == new && !fresh) continue
            if (old?.name != new.name || fresh) HomeAssistant.discovery(new, store.data.homeId).forEach { (topic, text) -> connection?.publish(topic, text) }
            connection?.publish(HomeAssistant.stateTopic(new), new.json().toString())
            HomeEvents.changes(old, new).forEach { post(it, new) }
        }
        known = now
    }

    private fun connect(address: Broker): Mqtt {
        val id = store.data.homeId
        lateinit var m: Mqtt
        m = Mqtt(address, settings.user, settings.password, "schlummerfunk-$id", HomeAssistant.aliveTopic(id)) { s ->
            scope.launch { if (mqtt === m && broker != s) { broker = s; Diag.log("mqtt $s"); changed() } }
        }
        mqtt = m
        return m
    }

    private fun states(state: UiState): List<HomeState> {
        val now = System.currentTimeMillis()
        val id = store.data.homeId
        fun moving(at: Long) = now - at in 0..30_000
        if (state.role == Role.BABY) return listOf(HomeState(id, state.settings.babyName.ifEmpty { phone }, state.noisy, moving(state.movedAt),
            state.micOk && state.micLevel != null, state.battery, state.charging,
            when { !state.micOk -> AlarmReason.MICROPHONE; state.hot -> AlarmReason.BABY_HOT; else -> null }?.name?.lowercase()))
        return state.babies.map { b ->
            HomeState("$id-${b.id.take(8)}", b.name, b.crying, moving(b.movedAt), b.health == LinkHealth.OK && b.micOk, b.battery, b.charging,
                state.problems.filter { it.source == b.id && it.reason != AlarmReason.NOISE && it.reason != AlarmReason.MOTION }.minByOrNull { it.reason.ordinal }?.reason?.name?.lowercase())
        }
    }

    fun test() {
        webhook = null
        post("test", null)
    }

    /** One after the other. If the smart home is gone, old news are not worth waiting for. */
    private fun post(event: String, state: HomeState?) {
        val url = settings.webhook.ifEmpty { store.data.settings.home.webhook }
        if (!Webhook.isUrl(url) || waiting >= 20) return
        val before = last
        val text = HomeEvents.message(event, state, phone)
        waiting++
        last = scope.launch {
            before?.join()
            var ok = false
            for (attempt in 0..1) {
                if (attempt > 0) delay(2_000)
                ok = withContext(Dispatchers.IO) { Webhook.send(url, text) }?.let { it in 200..299 } == true
                if (ok) break
            }
            waiting--
            if (webhook != ok) { webhook = ok; changed() }
        }
    }
}
