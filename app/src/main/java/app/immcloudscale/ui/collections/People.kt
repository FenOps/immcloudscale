package app.immcloudscale.ui.collections

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.immcloudscale.data.immich.PersonDto
import app.immcloudscale.graph
import app.immcloudscale.ui.components.RemoteImage
import kotlinx.coroutines.launch

/** A person's display name: "Unnamed" until they have one. */
fun PersonDto.label() = name.ifBlank { "Unnamed" }

/** Immich's reasons for not merging someone, in plain words. */
fun mergeProblem(code: String?) = when (code) {
    "not_found" -> "they're no longer on the server"
    "no_permission" -> "you're not allowed to change them"
    "duplicate" -> "they're already the same person"
    else -> "the server said no"
}

/**
 * Picks the people that are really [into] (face recognition split them up). Their photos become [into]'s.
 * [people] is null while loading. [onMerge] gets the chosen ids, after the person confirmed.
 */
@Composable
fun MergePeopleDialog(
    intoId: String,
    into: String,
    people: List<PersonDto>?,
    onDismiss: () -> Unit,
    error: String? = null,
    onMerge: (List<String>) -> Unit,
) {
    val g = LocalContext.current.graph
    var chosen by rememberSaveable { mutableStateOf(setOf<String>()) }
    var confirm by rememberSaveable { mutableStateOf(false) }
    val name = into.ifBlank { "this person" }
    if (confirm) {
        val n = chosen.size
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(if (n == 1) "Merge 1 person into $name?" else "Merge $n people into $name?") },
            text = {
                Text(
                    "Their photos become $name's, and ${if (n == 1) "that person is" else "those people are"} removed from People." +
                        (if (into.isBlank()) " If one of them has a name, $name gets it." else "") + " You can't undo this.",
                )
            },
            confirmButton = {
                TextButton(onClick = { confirm = false; onMerge(chosen.toList()) }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                    Text("Merge")
                }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Who else is $name?") },
        text = {
            Column {
                RemoteImage(
                    g.immich.personThumbnailUrl(intoId), intoId,
                    Modifier.size(56.dp).clip(CircleShape).align(Alignment.CenterHorizontally),
                )
                Text(
                    "Pick the faces that are also $name. Face recognition sometimes splits one person into several.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp),
                )
                when {
                    error != null -> Text(error, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 16.dp))
                    people == null -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                    people.isEmpty() -> Text("There's nobody else in People.", modifier = Modifier.padding(top = 16.dp))
                    else -> LazyVerticalGrid(GridCells.Adaptive(76.dp), Modifier.padding(top = 12.dp).heightIn(max = 360.dp)) {
                        items(people, key = { it.id }) { p ->
                            val on = p.id in chosen
                            Column(
                                Modifier.padding(4.dp).toggleable(value = on, role = Role.Checkbox) { chosen = if (it) chosen + p.id else chosen - p.id },
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Box {
                                    RemoteImage(
                                        g.immich.personThumbnailUrl(p.id), p.id,
                                        Modifier.size(64.dp).clip(CircleShape)
                                            .then(if (on) Modifier.border(3.dp, MaterialTheme.colorScheme.primary, CircleShape) else Modifier),
                                    )
                                    if (on) Icon(
                                        Icons.Filled.CheckCircle, null, tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.align(Alignment.BottomEnd).size(22.dp),
                                    )
                                }
                                Text(
                                    p.label(), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    textAlign = TextAlign.Center, modifier = Modifier.padding(top = 4.dp),
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = chosen.isNotEmpty(), onClick = { confirm = true }) { Text(if (chosen.isEmpty()) "Merge" else "Merge (${chosen.size})") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Hiding takes a person out of People (strangers, posters); their photos stay. */
@Composable
fun HidePersonDialog(name: String, onDismiss: () -> Unit, busy: Boolean = false, error: String? = null, onHide: () -> Unit) = AlertDialog(
    onDismissRequest = { if (!busy) onDismiss() },
    title = { Text(if (name.isBlank()) "Hide this person?" else "Hide $name?") },
    text = {
        Column {
            Text("They won't appear in People. Their photos stay in your library. To show them again, go to Collections → People → Show hidden.")
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp)) }
        }
    },
    confirmButton = { TextButton(enabled = !busy, onClick = onHide) { Text(if (busy) "Hiding…" else "Hide") } },
    dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("Cancel") } },
)

/** The people hidden from People, each with a way back. [onShown] runs after one is shown again. */
@Composable
fun HiddenPeopleDialog(onDismiss: () -> Unit, onShown: () -> Unit) {
    val g = LocalContext.current.graph
    val scope = rememberCoroutineScope()
    var people by remember { mutableStateOf<List<PersonDto>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf<String?>(null) } // the one being shown again
    LaunchedEffect(Unit) {
        runCatching { g.immich.hiddenPeople() }
            .onSuccess { people = it }
            .onFailure { error = "Couldn't load hidden people. ${it.message.orEmpty()}".trim(); people = emptyList() }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Hidden people") },
        text = {
            val list = people
            when {
                list == null -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                error != null && list.isEmpty() -> Text(error!!, color = MaterialTheme.colorScheme.error)
                list.isEmpty() -> Text("Nobody is hidden.")
                else -> Column {
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(bottom = 8.dp)) }
                    LazyVerticalGrid(GridCells.Adaptive(88.dp), Modifier.heightIn(max = 360.dp)) {
                        items(list, key = { it.id }) { p ->
                            Column(Modifier.padding(4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                RemoteImage(g.immich.personThumbnailUrl(p.id), p.id, Modifier.size(64.dp).clip(CircleShape))
                                Text(p.label(), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
                                TextButton(
                                    enabled = busy == null,
                                    onClick = {
                                        busy = p.id
                                        error = null
                                        scope.launch {
                                            runCatching { g.immich.setPersonHidden(p.id, false) }
                                                .onSuccess { people = people?.filter { it.id != p.id }; onShown() }
                                                .onFailure { error = "Couldn't show ${p.label()} again. ${it.message.orEmpty()}".trim() }
                                            busy = null
                                        }
                                    },
                                    modifier = Modifier.semantics { contentDescription = "Show ${p.label()} in People" },
                                ) { Text(if (busy == p.id) "Showing…" else "Show") }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}
