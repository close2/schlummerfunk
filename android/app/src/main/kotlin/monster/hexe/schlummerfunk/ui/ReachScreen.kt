package monster.hexe.schlummerfunk.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.telephony.TelephonyManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import monster.hexe.schlummerfunk.R
import monster.hexe.schlummerfunk.common.Channel
import monster.hexe.schlummerfunk.common.Command
import monster.hexe.schlummerfunk.common.Contact
import monster.hexe.schlummerfunk.common.Reach
import monster.hexe.schlummerfunk.common.UiState
import monster.hexe.schlummerfunk.monitor.Notifier
import monster.hexe.schlummerfunk.protocol.Role
import monster.hexe.schlummerfunk.protocol.isPhoneNumber
import monster.hexe.schlummerfunk.protocol.isWebLink

/** What is missing before somebody can be called or written to. */
fun reachChecks(context: Context, reach: Reach): List<Item> = buildList {
    if (!reach.on) return@buildList
    fun granted(p: String) = context.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
    if (reach.calls || reach.texts) add(Item(R.string.check_sim, R.string.bad_sim,
        context.getSystemService(TelephonyManager::class.java)?.simState == TelephonyManager.SIM_STATE_READY, R.string.check_sim_text, serious = true))
    if (reach.calls) add(Item(R.string.check_call, R.string.bad_call, granted(Manifest.permission.CALL_PHONE), permission = Manifest.permission.CALL_PHONE, serious = true))
    if (reach.texts) add(Item(R.string.check_sms, R.string.bad_sms, granted(Manifest.permission.SEND_SMS), R.string.check_sms_text, permission = Manifest.permission.SEND_SMS, serious = true))
}

/** Lets the user choose one number. The app sees nothing else of the address book and needs no permission. */
private class PickNumber : androidx.activity.result.contract.ActivityResultContract<Unit, Uri?>() {
    override fun createIntent(context: Context, input: Unit) = Intent(Intent.ACTION_PICK, Phone.CONTENT_URI)
    override fun parseResult(resultCode: Int, intent: Intent?): Uri? = intent?.data
}

@Composable
fun ReachScreen(state: UiState, client: Client, requestPermission: (String) -> Unit) {
    val context = LocalContext.current
    val reach = state.settings.reach
    val baby = state.role == Role.BABY
    fun save(new: Reach) = client.send(Command.Save(client.state.value.settings.copy(reach = new)))
    fun ask(call: Boolean, sms: Boolean) {
        if (call && context.checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) requestPermission(Manifest.permission.CALL_PHONE)
        else if (sms && context.checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) requestPermission(Manifest.permission.SEND_SMS)
    }

    Text(stringResource(if (baby) R.string.reach_baby else R.string.reach_parent), color = MaterialTheme.colorScheme.onSurfaceVariant)
    Section {
        Toggle(stringResource(R.string.reach_on), reach.on) { save(reach.copy(on = it)) }
        if (reach.on) {
            Slide({ stringResource(if (baby) R.string.reach_delay_baby else R.string.reach_delay_parent, it) }, reach.delayMinutes, 1..15) { save(reach.copy(delayMinutes = it)) }
            Slide({ stringResource(R.string.reach_repeat, it) }, reach.repeatMinutes, 2..30) { save(reach.copy(repeatMinutes = it)) }
            if (baby) Sensitivity(state.settings, client)
        }
        reachChecks(context, reach).filter { !it.ok }.forEach { CheckRow(it, requestPermission) }
    }

    Section(stringResource(R.string.reach_people)) {
        reach.contacts.forEachIndexed { i, c ->
            fun set(new: Contact) {
                save(reach.copy(contacts = reach.contacts.toMutableList().also { it[i] = new }))
                ask(new.call && !c.call, new.sms && !c.sms)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.foundation.layout.Column(Modifier.weight(1f)) { Text(c.name); if (c.name != c.number) Small(c.number) }
                TextButton({ save(reach.copy(contacts = reach.contacts - c)) }) { Text(stringResource(R.string.remove)) }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(c.call, { set(c.copy(call = !c.call)) }, { Text(stringResource(R.string.reach_call)) })
                FilterChip(c.sms, { set(c.copy(sms = !c.sms)) }, { Text("SMS") })
                if (reach.signalUrl.isNotEmpty()) FilterChip(c.signal, { set(c.copy(signal = !c.signal)) }, { Text("Signal") })
            }
        }
        if (reach.contacts.isEmpty()) Small(stringResource(R.string.reach_people_text))
        var typing by remember { mutableStateOf<String?>(null) }
        var bad by remember { mutableStateOf(false) }
        fun add(name: String, number: String) {
            bad = !isPhoneNumber(number)
            if (bad || reach.contacts.any { it.number == number }) return
            save(reach.copy(contacts = reach.contacts + Contact(name.trim().take(40).ifEmpty { number }, number)))
            ask(true, false)
        }
        val pick = rememberLauncherForActivityResult(PickNumber()) { uri ->
            if (uri != null) try {
                context.contentResolver.query(uri, arrayOf(Phone.DISPLAY_NAME, Phone.NUMBER), null, null, null)?.use {
                    if (it.moveToFirst()) add(it.getString(0).orEmpty(), it.getString(1).orEmpty())
                }
            } catch (_: SecurityException) { bad = true }
        }
        if (reach.contacts.size < 5) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton({ try { pick.launch(Unit) } catch (_: android.content.ActivityNotFoundException) { typing = "" } }) { Text(stringResource(R.string.reach_pick)) }
            TextButton({ typing = "" }) { Text(stringResource(R.string.reach_type)) }
        }
        if (bad) Small(stringResource(R.string.reach_bad_number), Bad)
        typing?.let { text ->
            AlertDialog({ typing = null }, { TextButton({ add("", text.trim()); typing = null }, enabled = isPhoneNumber(text.trim())) { Text(stringResource(R.string.ok)) } },
                dismissButton = { TextButton({ typing = null }) { Text(stringResource(R.string.cancel)) } },
                text = { OutlinedTextField(text, { typing = it.take(30) }, singleLine = true, label = { Text(stringResource(R.string.reach_number)) },
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Phone)) })
        }
        if (reach.calls) Test(Channel.CALL, R.string.reach_test_call, state, client)
        if (reach.texts) Test(Channel.SMS, R.string.reach_test_sms, state, client)
        if (reach.calls) Small(stringResource(R.string.reach_call_text))
    }

    Section("Telegram") {
        Small(stringResource(R.string.telegram_text))
        Field(stringResource(R.string.telegram_token), reach.telegramToken, valid = { it.isEmpty() || Regex("\\d+:[A-Za-z0-9_-]{20,}").matches(it) },
            error = stringResource(R.string.invalid)) { save(reach.copy(telegramToken = it, telegramChat = "", telegramName = "")) }
        if (reach.telegramToken.isNotEmpty()) {
            val scope = rememberCoroutineScope()
            var chats by remember { mutableStateOf<List<Pair<String, String>>?>(null) }
            var message by remember { mutableStateOf<Int?>(null) }
            if (reach.telegramChat.isNotEmpty()) Text(stringResource(R.string.telegram_to, reach.telegramName))
            TextButton({
                scope.launch {
                    chats = withContext(Dispatchers.IO) { Notifier.telegramChats(reach.telegramToken) }
                    message = if (chats == null) R.string.telegram_bad else if (chats!!.isEmpty()) R.string.telegram_none else null
                }
            }) { Text(stringResource(R.string.telegram_find)) }
            message?.let { Small(stringResource(it), Warn) }
            chats?.takeIf { it.isNotEmpty() }?.let { Choice(it, reach.telegramChat.let { id -> it.find { c -> c.first == id }?.first ?: "" }) { id ->
                save(reach.copy(telegramChat = id, telegramName = it.first { c -> c.first == id }.second)) } }
            if (reach.telegramChat.isNotEmpty()) Test(Channel.TELEGRAM, R.string.reach_test, state, client)
        }
    }

    Section("ntfy") {
        Small(stringResource(R.string.ntfy_text))
        Field(stringResource(R.string.ntfy_url), reach.ntfyUrl, valid = ::isServiceUrl, error = stringResource(R.string.invalid)) { save(reach.copy(ntfyUrl = it)) }
        if (reach.ntfyUrl.isNotEmpty()) Test(Channel.NTFY, R.string.reach_test, state, client)
    }

    Section("Signal") {
        Small(stringResource(R.string.signal_text))
        Field(stringResource(R.string.signal_url), reach.signalUrl, valid = ::isServiceUrl, error = stringResource(R.string.invalid)) { save(reach.copy(signalUrl = it)) }
        if (reach.signalUrl.isNotEmpty()) {
            Field(stringResource(R.string.signal_from), reach.signalFrom, valid = { it.isEmpty() || isPhoneNumber(it) }, error = stringResource(R.string.invalid)) { save(reach.copy(signalFrom = it)) }
            if (reach.contacts.any { it.signal }) Test(Channel.SIGNAL, R.string.reach_test, state, client) else Small(stringResource(R.string.signal_people), Warn)
        }
    }
    Small(stringResource(R.string.reach_privacy))
}

private fun isServiceUrl(text: String) = text.isEmpty() || isWebLink(text)

@Composable
private fun Test(channel: Channel, title: Int, state: UiState, client: Client) = Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    TextButton({ client.send(Command.TestReach(channel)) }) { Text(stringResource(title)) }
    state.reached[channel]?.let { Symbol(if (it) R.drawable.ic_good else R.drawable.ic_warning, if (it) Good else Bad); Small(stringResource(if (it) R.string.reach_sent else R.string.reach_failed)) }
}
