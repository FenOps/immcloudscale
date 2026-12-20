package app.immcloudscale.ui.mail

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Mail
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.immcloudscale.data.mail.MailStatus
import app.immcloudscale.data.mail.Mailbox
import app.immcloudscale.data.mail.NewMailbox
import app.immcloudscale.graph
import app.immcloudscale.ui.components.CenteredLoading
import app.immcloudscale.ui.components.EmptyState
import app.immcloudscale.ui.components.ErrorState
import app.immcloudscale.ui.components.SectionHeader
import app.immcloudscale.ui.components.formatAgo
import app.immcloudscale.ui.components.formatBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Instant

/** Mail providers with their usual server and what kind of password they need. */
enum class MailProvider(val label: String, val domains: List<String>, val hint: String) {
    Gmail("Gmail", listOf("gmail.com", "googlemail.com"),
        "Use an app password, not your Google password: turn on 2-Step Verification, then create one at myaccount.google.com/apppasswords. Also check IMAP is on in Gmail's settings."),
    Yahoo("Yahoo", listOf("yahoo.com", "ymail.com"), "Use an app password from Yahoo's Account security page."),
    ICloud("iCloud", listOf("icloud.com", "me.com", "mac.com"), "Use an app-specific password from account.apple.com (Sign-In and Security)."),
    Other("Other (IMAP)", emptyList(),
        "Your mail provider's help or settings page lists its incoming (IMAP) server, usually on port 993 with SSL. Use the mailbox's own password. (Outlook.com and Hotmail don't allow this any more.)");

    companion object {
        fun of(email: String): MailProvider = entries.firstOrNull { p -> p.domains.any { email.trim().lowercase().endsWith("@$it") } } ?: Other
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MailboxesScreen(onBack: () -> Unit) {
    val g = LocalContext.current.graph
    val me by g.settingsState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val snack = remember { SnackbarHostState() }
    var status by remember { mutableStateOf<MailStatus?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var adding by remember { mutableStateOf(false) }
    var people by remember { mutableStateOf<List<String>>(emptyList()) }
    var removing by remember { mutableStateOf<Mailbox?>(null) }
    var password by remember { mutableStateOf<Mailbox?>(null) }
    var assigning by remember { mutableStateOf<Mailbox?>(null) }
    var following by remember { mutableStateOf<Mailbox?>(null) }
    var passwordToFollow by remember { mutableStateOf(false) } // the password is asked for to turn following on
    var removingHeld by remember { mutableStateOf<Mailbox?>(null) }
    var busy by remember { mutableStateOf(false) }

    suspend fun load() {
        runCatching { g.mail.status() }.onSuccess { status = it; error = null }.onFailure { error = it.message ?: "Couldn't reach your server" }
    }
    fun act(done: String? = null, block: suspend () -> Unit) = scope.launch {
        busy = true
        try {
            block()
            done?.let { snack.showSnackbar(it) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            snack.showSnackbar(e.message ?: "Something went wrong")
        } finally {
            busy = false
        }
        load()
    }
    // A check runs on the NAS after following is turned on: show its result when it's done.
    val checking = status?.accounts.orEmpty().any { it.followDeletes && it.followChecked == null }
    LaunchedEffect(checking) {
        var polls = 0
        while (checking) {
            delay(if (polls++ < 60) 5_000 else 30_000) // a big mailbox takes a while
            load()
        }
    }
    LaunchedEffect(Unit) {
        load()
        people = runCatching { g.members.members().map { it.name } }.getOrDefault(emptyList()) // admins only; others get a 403
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Mailboxes") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            )
        },
        floatingActionButton = {
            if (status?.configured == true) ExtendedFloatingActionButton(onClick = { adding = true }, icon = { Icon(Icons.Outlined.Add, null) }, text = { Text("Add a mailbox") })
        },
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        val s = status
        Box(Modifier.fillMaxSize().padding(pad)) {
            when {
                s == null && error != null -> ErrorState(error!!, { scope.launch { load() } })
                s == null -> CenteredLoading()
                !s.configured -> EmptyState(Icons.Outlined.Mail, "Email isn't set up on your server yet", "On the NAS, install Bichon, then run: sudo ics-server mail connect")
                else -> LazyColumn(Modifier.fillMaxSize()) {
                    item { SectionHeader("Your mailboxes") }
                    if (s.accounts.isEmpty()) item {
                        Text(
                            "None yet. Add a mailbox: its mail is copied to your NAS, and you can search it in Mail.",
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                    }
                    items(s.accounts, key = { "a" + it.id }) { m ->
                        MailboxRow(m) { close ->
                            DropdownMenuItem(text = { Text(if (m.paused) "Resume copying" else "Pause copying") }, onClick = {
                                close(); act(if (m.paused) "Copying again" else "Paused: nothing new is copied") { g.mail.pause(m.id, !m.paused) }
                            })
                            if (!m.deletesOnServer) DropdownMenuItem(text = { Text("Enter password (to delete on the mail server)") }, onClick = { close(); password = m })
                            DropdownMenuItem(text = { Text("Remove from NAS", color = MaterialTheme.colorScheme.error) }, onClick = { close(); removing = m })
                        }
                        FollowDeletesRow(m, enabled = !busy, onRemoveHeld = { removingHeld = m }) { on ->
                            when {
                                !on -> act("Off: the NAS keeps everything from now on. Emails already removed don't come back.") { g.mail.follow(m.id, false) }
                                !m.deletesOnServer -> { password = m; passwordToFollow = true } // the NAS signs in to the mailbox to see what's there
                                else -> following = m
                            }
                        }
                        HorizontalDivider(Modifier.padding(start = 56.dp))
                    }
                    if (s.unassigned.isNotEmpty()) {
                        item { SectionHeader("Not given to anyone") }
                        item {
                            Text(
                                "Added in the archive's own web page. Give each to the person it belongs to: only they will see it.",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 16.dp),
                            )
                        }
                        items(s.unassigned, key = { "u" + it.id }) { m ->
                            MailboxRow(m, action = { TextButton(onClick = { assigning = m }) { Text("Give to") } })
                        }
                    }
                    item { Box(Modifier.padding(48.dp)) }
                }
            }
            if (busy) CircularProgressIndicator(Modifier.padding(24.dp).align(Alignment.TopCenter))
        }
    }

    if (adding) AddMailboxDialog(people, me.ncUser.ifBlank { me.immichUserName }, onDismiss = { adding = false }) { m ->
        adding = false
        act("Added ${m.email}. Copying starts now; a big mailbox can take a few hours.") { g.mail.add(m) }
    }
    removing?.let { m ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Remove ${m.email} from your NAS?") },
            text = { Text("Copying stops and all ${"%,d".format(m.count)} archived emails are deleted from your NAS. Nothing changes in the mailbox itself.") },
            confirmButton = { TextButton(onClick = { removing = null; act("Removed ${m.email}") { g.mail.remove(m.id) } }) { Text("Remove", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Cancel") } },
        )
    }
    password?.let { m ->
        if (passwordToFollow) {
            MailboxPasswordDialog(
                m.email, onDismiss = { password = null; passwordToFollow = false },
                reason = "check which emails you've deleted in ${providerOf(m.email)}. Deleting an email in this app will then also delete it there",
                confirm = "Save and continue",
            ) { p ->
                password = null; passwordToFollow = false
                act { g.mail.setPassword(m.id, p); following = m }
            }
        } else {
            MailboxPasswordDialog(m.email, onDismiss = { password = null }) { p -> password = null; act("Saved: deleting now also deletes on the mail server") { g.mail.setPassword(m.id, p) } }
        }
    }
    following?.let { m ->
        ConfirmFollowDeletes(m, onDismiss = { following = null }) {
            following = null
            act("On: comparing with ${m.email} now") { g.mail.follow(m.id, true) }
        }
    }
    removingHeld?.let { m ->
        val n = m.followPending
        val where = providerOf(m.email)
        AlertDialog(
            onDismissRequest = { removingHeld = null },
            title = { Text("Remove ${emails(n)} from your NAS?") },
            text = {
                Text(
                    "${emails(n)} on your NAS are no longer in ${m.email}. That's more than usual, so they were kept.\n\n" +
                        "If you did delete them in $where, remove them. If not, keep them: $where may be hiding some mail from the NAS." +
                        if (MailProvider.of(m.email) == MailProvider.Gmail) {
                            "\n\nIn Gmail, open Settings > Forwarding and POP/IMAP and set Folder size limits to \"Do not limit\"."
                        } else "",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = { removingHeld = null; act("Removing them now") { g.mail.follow(m.id, true, n) } },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text("Remove ${"%,d".format(n)}") }
            },
            dismissButton = { TextButton(onClick = { removingHeld = null }) { Text("Keep them") } },
        )
    }
    assigning?.let { m ->
        AlertDialog(
            onDismissRequest = { assigning = null },
            title = { Text("Whose is ${m.email}?") },
            text = {
                Column {
                    if (people.isEmpty()) Text("Only admins can give out mailboxes.")
                    people.forEach { p ->
                        ListItem(
                            headlineContent = { Text(p) },
                            modifier = Modifier.fillMaxWidth().clickable { assigning = null; act("${m.email} is now $p's") { g.mail.assign(m.id, p) } },
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { assigning = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun MailboxRow(m: Mailbox, action: (@Composable () -> Unit)? = null, menu: @Composable (close: () -> Unit) -> Unit = {}) {
    var open by remember { mutableStateOf(false) }
    val last = m.lastSync?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
    ListItem(
        leadingContent = { Icon(Icons.Outlined.Mail, null) },
        headlineContent = { Text(m.email) },
        supportingContent = {
            Text(
                listOfNotNull(
                    "${"%,d".format(m.count)} email${if (m.count == 1) "" else "s"} · ${formatBytes(m.bytes)}",
                    when {
                        m.paused -> "paused"
                        m.syncing -> "copying now"
                        last != null -> "checked ${formatAgo(last)}"
                        else -> null
                    },
                    m.error?.let { "problem: $it" },
                ).joinToString(" · "),
                color = if (m.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        trailingContent = {
            if (action != null) action()
            else Box {
                IconButton(onClick = { open = true }) { Icon(Icons.Filled.MoreVert, "Options for ${m.email}") }
                DropdownMenu(open, { open = false }) { menu { open = false } }
            }
        },
    )
}

/** What to call the mailbox's provider: "Gmail" for Google addresses, else its domain. */
internal fun providerOf(email: String): String =
    MailProvider.of(email).let { if (it == MailProvider.Other) email.substringAfterLast('@').lowercase() else it.label }

private fun emails(n: Int) = "%,d ".format(n) + if (n == 1) "email" else "emails"

/** The switch for taking out of the NAS what's deleted in the mailbox itself, with how the last check went. */
@Composable
internal fun FollowDeletesRow(m: Mailbox, enabled: Boolean = true, onRemoveHeld: () -> Unit = {}, onChange: (Boolean) -> Unit) {
    val checked = m.followChecked?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
    val where = providerOf(m.email)
    val held = m.followDeletes && m.followPending > 0
    val comparing = m.followDeletes && !held && m.followError == null && checked == null
    Column {
        ListItem(
            leadingContent = { Spacer(Modifier.width(24.dp)) },
            headlineContent = { Text("Remove emails I delete in $where") },
            supportingContent = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (comparing) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                    Text(
                        when {
                            !m.followDeletes -> "Off: the NAS keeps a copy of every email, even ones you delete in $where"
                            held -> "${emails(m.followPending)} no longer in $where. That's more than usual, so the NAS kept them."
                            m.followError != null -> "Couldn't check just now. It will try again in a few hours."
                            comparing -> "Comparing with $where… A big mailbox can take a while. You can leave this page."
                            else -> "Last compared ${formatAgo(checked!!)}" +
                                if (m.followRemoved > 0) " · removed ${"%,d".format(m.followRemoved)} from NAS" else " · nothing to remove"
                        },
                        color = if (held) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            trailingContent = { Switch(checked = m.followDeletes, onCheckedChange = null, enabled = enabled) },
            modifier = Modifier.toggleable(value = m.followDeletes, enabled = enabled, role = Role.Switch, onValueChange = onChange),
        )
        if (held) {
            OutlinedButton(onClick = onRemoveHeld, enabled = enabled, modifier = Modifier.padding(start = 56.dp, bottom = 8.dp)) {
                Text("Review ${emails(m.followPending)}")
            }
        }
    }
}

/** Turning it on can't be undone for what it removes: says so first, and that the NAS stops being a backup. */
@Composable
internal fun ConfirmFollowDeletes(m: Mailbox, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    val where = providerOf(m.email)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Remove deleted emails from your NAS?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "The NAS will no longer be a backup of $where: if an email is deleted there by mistake, the NAS can't bring it back.",
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "About every 6 hours the NAS checks ${m.email} and removes emails that are gone from it (deleted, in Trash or Spam). " +
                        "The first check also removes emails you deleted earlier. Archived emails stay.",
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Turn on and remove") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Adds a mailbox: the provider fills in its server; any other provider needs its IMAP server. */
@Composable
internal fun AddMailboxDialog(people: List<String>, me: String, onDismiss: () -> Unit, onAdd: (NewMailbox) -> Unit) {
    var email by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var provider by remember { mutableStateOf(MailProvider.Gmail) }
    var picked by remember { mutableStateOf(false) } // chosen by hand: typing the address doesn't change it any more
    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("993") }
    var security by remember { mutableStateOf("ssl") }
    var login by remember { mutableStateOf("") }
    var forPerson by remember { mutableStateOf("") }
    var showPass by remember { mutableStateOf(false) }
    val other = provider == MailProvider.Other
    val ok = email.contains("@") && pass.isNotBlank() && (!other || host.isNotBlank())
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add a mailbox") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Picker("Provider", provider.label, MailProvider.entries.map { it.label }) { i -> provider = MailProvider.entries[i]; picked = true }
                OutlinedTextField(
                    email, { email = it; if (!picked) provider = MailProvider.of(it) }, label = { Text("Email address") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next), modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    pass, { pass = it }, label = { Text(if (other) "Password" else "App password") }, singleLine = true,
                    visualTransformation = if (showPass) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showPass = !showPass }) {
                            Icon(if (showPass) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility, if (showPass) "Hide password" else "Show password")
                        }
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done), modifier = Modifier.fillMaxWidth(),
                )
                Text(provider.hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (other) {
                    OutlinedTextField(host, { host = it.trim() }, label = { Text("Incoming (IMAP) server") }, placeholder = { Text("mail.example.com") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5) }, label = { Text("Port") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
                    val kinds = listOf("ssl" to "SSL/TLS", "starttls" to "STARTTLS", "none" to "None (not recommended)")
                    Picker("Security", kinds.first { it.first == security }.second, kinds.map { it.second }) { i ->
                        security = kinds[i].first
                        if (port == "993" || port == "143") port = if (security == "ssl") "993" else "143"
                    }
                    OutlinedTextField(login, { login = it.trim() }, label = { Text("Username (if not the email address)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }
                if (people.size > 1) {
                    Picker("Whose mailbox", forPerson.ifBlank { "$me (you)" }, people.map { if (it == me) "$it (you)" else it }) { i ->
                        forPerson = people[i].takeIf { it != me }.orEmpty()
                    }
                }
                Text(
                    "Deleting an email in the app deletes it here and in the mailbox too, so your server keeps this password (only on the NAS).",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(enabled = ok, onClick = {
                onAdd(
                    if (other) NewMailbox(email.trim(), pass, host, port.toIntOrNull() ?: 993, security, login, forPerson)
                    else NewMailbox(email.trim(), pass, forPerson = forPerson),
                )
            }) { Text("Add") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** A read-only field that opens a list to pick from. */
@Composable
private fun Picker(label: String, value: String, options: List<String>, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedTextField(
            value, {}, readOnly = true, label = { Text(label) },
            trailingIcon = { Icon(Icons.Filled.ArrowDropDown, null) },
            modifier = Modifier.fillMaxWidth(),
        )
        // Over the field, so a tap anywhere on it opens the list.
        Box(Modifier.matchParentSize().clickable(onClickLabel = "Choose $label") { open = true })
        DropdownMenu(open, { open = false }) {
            options.forEachIndexed { i, o -> DropdownMenuItem(text = { Text(o) }, onClick = { open = false; onPick(i) }) }
        }
    }
}
