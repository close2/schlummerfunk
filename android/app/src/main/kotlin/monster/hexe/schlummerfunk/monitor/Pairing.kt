package monster.hexe.schlummerfunk.monitor

import java.net.InetSocketAddress
import monster.hexe.schlummerfunk.common.PairingPhase
import monster.hexe.schlummerfunk.common.PairingState
import monster.hexe.schlummerfunk.common.Settings
import monster.hexe.schlummerfunk.protocol.Crypto
import monster.hexe.schlummerfunk.protocol.Invite
import monster.hexe.schlummerfunk.protocol.PROTOCOL_MIN_VERSION
import monster.hexe.schlummerfunk.protocol.PROTOCOL_VERSION
import monster.hexe.schlummerfunk.protocol.PairKeys
import monster.hexe.schlummerfunk.protocol.PairingExchange
import monster.hexe.schlummerfunk.protocol.Role
import monster.hexe.schlummerfunk.protocol.Signal
import monster.hexe.schlummerfunk.protocol.SignalSequence
import monster.hexe.schlummerfunk.protocol.Signaling
import monster.hexe.schlummerfunk.protocol.comparisonCode
import monster.hexe.schlummerfunk.protocol.fingerprint
import monster.hexe.schlummerfunk.protocol.parseHostPort
import monster.hexe.schlummerfunk.protocol.toBase64
import monster.hexe.schlummerfunk.protocol.toHex

/** Exchanges the permanent key between two phones, see PROTOCOL.md. Time is wall clock time, because the code has an expiry date. */
class Pairing private constructor(
    private val role: Role,
    private val invite: Invite,
    private val signaling: Signaling,
    private val settings: Settings,
    private val exchange: PairingExchange,
    /** How many phones may still be added. */
    private val places: Int,
    /** The other side is a browser that only watches. This baby phone has scanned its code. */
    private val viewer: Boolean = false,
    private val onPaired: (StoredPair) -> Unit,
) {
    private val sequence = SignalSequence()
    private val sid = Crypto.randomId()

    /** A parent phone that has scanned the code. Several may do so at the same time. */
    private class Request(val key: String, val sid: String, val name: String, val compare: String) { var reply: Signal? = null }

    /** Baby phone: by public key, in the order in which they came. */
    private val requests = LinkedHashMap<String, Request>()
    private var asking: Request? = null
    private var ticks = 0
    private val startedAt = System.currentTimeMillis()

    var state = PairingState(if (role == Role.BABY && !viewer) PairingPhase.SHOW_CODE else PairingPhase.SEARCHING,
        code = if (role == Role.BABY && !viewer) invite.encode() else "", peerName = invite.name,
        compare = if (role == Role.PARENT) comparisonCode(invite.secret, invite.pk, exchange.publicKey) else "")
        private set

    private fun signal(kind: String) = Signal(kind, PROTOCOL_VERSION, PROTOCOL_MIN_VERSION, sid, name = settings.deviceName, pub = exchange.publicKey)
    private fun send(signal: Signal) = signaling.send(ID, sequence.number(signal))

    fun onReachable() {
        if (role == Role.PARENT && state.phase == PairingPhase.SEARCHING) {
            state = state.copy(phase = PairingPhase.WAIT_CONFIRM)
            send(signal(Signal.PAIR_REQUEST))
        }
    }

    fun onSignal(signal: Signal) {
        when (signal.k) {
            Signal.PAIR_REQUEST -> if (viewer) onViewer(signal) else if (role == Role.BABY) {
                val key = signal.pub ?: return
                val known = requests[key]
                if (known != null) known.reply?.let(::send) // our answer was lost
                else if (requests.size < places && System.currentTimeMillis() / 1000 <= invite.exp + 60) {
                    if (!signal.compatible) { if (requests.isEmpty()) finish(PairingPhase.OUTDATED); return }
                    requests[key] = Request(key, signal.sid, clean(signal.name), comparisonCode(invite.secret, invite.pk, key))
                    if (asking == null) askNext()
                }
            }
            // Somebody with a photo of the code could answer, too, but does not have the key of the baby phone.
            // [Signal.to] is missing in answers of older versions, which know one parent phone only.
            Signal.PAIR_OK -> if (role == Role.PARENT && !finished && (signal.to == null || signal.to == sid) && fingerprint(signal.pub.orEmpty()) == invite.pk) {
                if (!signal.compatible) finish(PairingPhase.OUTDATED)
                else save(signal.pub!!, clean(signal.name))
            }
            Signal.PAIR_NO -> if (role == Role.PARENT && !finished && (signal.to == null || signal.to == sid)) finish(PairingPhase.REFUSED)
        }
    }

    /** The key belongs to the screen that the user has just scanned, so there are no digits to compare. */
    private fun onViewer(signal: Signal) {
        val key = signal.pub?.takeIf { fingerprint(it) == invite.pk } ?: return
        val known = requests[key]
        if (known != null) known.reply?.let(::send)
        else if (!finished) {
            if (!signal.compatible) return finish(PairingPhase.OUTDATED)
            requests[key] = Request(key, signal.sid, clean(signal.name), "").apply { reply = signal(Signal.PAIR_OK).copy(to = signal.sid) }
            save(key, clean(signal.name))
            if (state.phase == PairingPhase.DONE) requests[key]?.reply?.let(::send)
        }
    }

    /** The user of the baby phone has decided. */
    fun answer(accept: Boolean) {
        val request = asking ?: return
        request.reply = signal(if (accept) Signal.PAIR_OK else Signal.PAIR_NO).copy(to = request.sid).also(::send)
        if (accept) save(request.key, request.name) else finish(PairingPhase.REFUSED)
        askNext()
    }

    private fun askNext() {
        val next = requests.values.firstOrNull { it.reply == null }
        asking = next
        if (next != null) state = state.copy(phase = PairingPhase.CONFIRM, peerName = next.name, compare = next.compare)
    }

    private fun save(publicKey: String, name: String) {
        val key = exchange.pairKey(publicKey) ?: return finish(PairingPhase.INVALID)
        onPaired(StoredPair(Crypto.hkdf(key, "sf1 pair-id").copyOf(8).toHex(), name, role, key.toBase64(), invite.server,
            invite.relayKey.orEmpty(), if (role == Role.PARENT) invite.lan.take(8) else emptyList(), viewer = viewer))
        finish(PairingPhase.DONE)
    }

    private fun finish(phase: PairingPhase) {
        state = state.copy(phase = phase, code = "")
    }

    private val finished get() = state.phase !in setOf(PairingPhase.SHOW_CODE, PairingPhase.CONFIRM, PairingPhase.SEARCHING, PairingPhase.WAIT_CONFIRM)

    /** Twice per second. */
    fun tick() {
        if (finished) return
        val now = System.currentTimeMillis()
        when (state.phase) {
            PairingPhase.SHOW_CODE -> if (now / 1000 > invite.exp) finish(PairingPhase.EXPIRED)
            PairingPhase.SEARCHING, PairingPhase.WAIT_CONFIRM -> {
                if (now - startedAt > (Invite.LIFETIME_SECONDS + 60) * 1000) finish(PairingPhase.EXPIRED)
                else if (++ticks % 4 == 0 && !viewer) {
                    signaling.connectLan()
                    signaling.joinAgain(ID)
                    send(signal(Signal.PAIR_REQUEST))
                }
            }
            else -> {}
        }
    }

    /** Another device has taken the baby phone's place on the server: someone with the code is trying to get in between. */
    fun onReplaced() {
        if (role == Role.BABY && !viewer && !finished) finish(PairingPhase.INVALID)
    }

    fun close() = signaling.remove(ID)

    companion object {
        /** Identifies the pairing among the peers of [Signaling]. */
        const val ID = "pairing"

        private fun clean(name: String?) = name.orEmpty().filter { !it.isISOControl() }.trim().take(40).ifEmpty { "?" }

        fun asBaby(signaling: Signaling, settings: Settings, addresses: List<String>, port: Int, places: Int = 4, onPaired: (StoredPair) -> Unit): Pairing {
            val new = Invite.create(settings.deviceName, settings.server, settings.relayKey.ifEmpty { null },
                addresses.map { "$it:$port" }, System.currentTimeMillis() / 1000)
            val exchange = PairingExchange(new.secret)
            val invite = new.copy(pk = fingerprint(exchange.publicKey))
            signaling.add(ID, PairKeys(invite.secret), invite.server, invite.relayKey)
            return Pairing(Role.BABY, invite, signaling, settings, exchange, places, onPaired = onPaired)
        }

        fun asParent(signaling: Signaling, settings: Settings, invite: Invite, onPaired: (StoredPair) -> Unit): Pairing {
            val pairing = Pairing(Role.PARENT, invite, signaling, settings, PairingExchange(invite.secret), 1, onPaired = onPaired)
            val lan: List<InetSocketAddress> = invite.lan.take(8).mapNotNull(::parseHostPort)
            signaling.add(ID, PairKeys(invite.secret), invite.server, invite.relayKey, lan)
            return pairing
        }

        /** Baby phone: lets the browser that shows this code watch. */
        fun asBabyForViewer(signaling: Signaling, settings: Settings, invite: Invite, onPaired: (StoredPair) -> Unit): Pairing {
            signaling.add(ID, PairKeys(invite.secret), invite.server, null)
            return Pairing(Role.BABY, invite, signaling, settings, PairingExchange(invite.secret), 1, viewer = true, onPaired)
        }
    }
}
