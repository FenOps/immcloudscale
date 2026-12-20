package app.immcloudscale.ui.mail

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.immcloudscale.AppGraph
import app.immcloudscale.data.HttpException
import app.immcloudscale.data.mail.MailDeleteFail
import app.immcloudscale.data.mail.MailItem
import app.immcloudscale.data.mail.MailQuery
import app.immcloudscale.data.mail.MailStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class MailState(
    val status: MailStatus? = null,
    val query: MailQuery = MailQuery(),
    val items: List<MailItem> = emptyList(),
    val page: Int = 0,
    val more: Boolean = false,
    val loading: Boolean = false,
    val error: String? = null,
    val selected: Set<String> = emptySet(), // "account/id"
    val deleting: Pair<Int, Int>? = null, // done, of how many
    val hidden: Set<String> = emptySet(), // deleted or being deleted, whatever the server still lists
    val message: String? = null,
    val needPassword: String? = null, // a mailbox whose password the server needs before it can delete there
    val retry: Set<String> = emptySet(), // what to delete once it has that password
) {
    val shown = items.filter { it.key() !in hidden }
}

fun MailItem.key() = "$account/$id"

class MailViewModel(private val g: AppGraph) : ViewModel() {
    private val _state = MutableStateFlow(MailState())
    val state: StateFlow<MailState> = _state
    private var job: Job? = null

    /**
     * Brings the mailboxes up to date; the list is reloaded only when [full] (pull to refresh) or still empty, so
     * coming back from a message keeps the place in a long list.
     */
    fun refresh(full: Boolean = false) {
        viewModelScope.launch {
            val st = runCatching { g.mail.status() }
            st.onSuccess { s -> _state.update { it.copy(status = s, error = null) } }
                .onFailure { e -> if (_state.value.status == null) _state.update { it.copy(error = e.message ?: "Couldn't reach your server") } }
            if (st.getOrNull()?.accounts?.isNotEmpty() == true && (full || _state.value.items.isEmpty())) load(reset = true)
        }
    }

    fun search(text: String) {
        if (text == _state.value.query.text) return
        _state.update { it.copy(query = it.query.copy(text = text)) }
        load(reset = true, debounce = true)
    }
    fun filterAccount(id: String?) { _state.update { it.copy(query = it.query.copy(account = id)) }; load(reset = true) }
    fun filterAttachments(on: Boolean) { _state.update { it.copy(query = it.query.copy(hasAttachment = on)) }; load(reset = true) }

    fun loadMore() {
        val s = _state.value
        if (s.more && !s.loading && s.deleting == null) load(reset = false)
    }

    private fun load(reset: Boolean, debounce: Boolean = false) {
        if (reset) job?.cancel() else if (job?.isActive == true) return
        job = viewModelScope.launch {
            if (debounce) delay(350) // wait for the typing to pause
            val s = _state.value
            val page = if (reset) 1 else s.page + 1
            _state.update { it.copy(loading = true, error = null) }
            try {
                val p = g.mail.search(s.query, page)
                _state.update { st ->
                    val items = if (reset) p.items else (st.items + p.items).distinctBy { it.key() }
                    st.copy(items = items, page = page, more = p.more, loading = false, selected = if (reset) emptySet() else st.selected)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _state.update { it.copy(loading = false, error = e.message ?: "Couldn't search your mail") }
            }
        }
    }

    fun toggle(m: MailItem) = _state.update { s -> s.copy(selected = if (m.key() in s.selected) s.selected - m.key() else s.selected + m.key()) }
    fun selectAll() = _state.update { s -> s.copy(selected = s.shown.mapTo(HashSet()) { it.key() }) }
    fun clearSelection() = _state.update { it.copy(selected = emptySet()) }
    fun consumeMessage() = _state.update { it.copy(message = null) }
    fun dismissPassword() = _state.update { it.copy(needPassword = null, retry = emptySet()) }

    init {
        viewModelScope.launch { MailDeletion.hidden.collect { h -> _state.update { it.copy(hidden = h, selected = it.selected - h) } } }
        viewModelScope.launch { MailDeletion.progress.collect { p -> _state.update { it.copy(deleting = p) } } }
        viewModelScope.launch {
            MailDeletion.finished.collect { f ->
                if (f == null) return@collect
                MailDeletion.finished.value = null
                _state.update {
                    it.copy(
                        // Not added to emails picked meanwhile: those weren't confirmed.
                        selected = it.selected.ifEmpty { f.kept.filterTo(HashSet()) { k -> it.items.any { m -> m.key() == k } } },
                        // What was deleted moved the later emails up a page: go through the pages again when scrolling.
                        page = if (f.deleted > 0) 0 else it.page, more = it.more || f.deleted > 0,
                        needPassword = f.needPassword,
                        retry = if (f.needPassword != null) f.kept else emptySet(), message = f.message,
                    )
                }
            }
        }
    }

    /** Deletes the picked messages from the mail server and the archive, also when the screen is left meanwhile. */
    fun deleteSelected() = delete(_state.value.selected.toList())

    private fun delete(keys: List<String>) {
        if (keys.isEmpty() || MailDeletion.job?.isActive == true) return
        MailDeletion.hidden.update { it + keys }
        MailDeletion.progress.value = 0 to keys.size
        MailDeletion.job = g.scope.launch {
            val left = keys.toMutableSet() // not deleted (yet)
            var deleted = 0
            val failed = mutableListOf<MailDeleteFail>()
            var needPassword: String? = null
            var error: String? = null
            try {
                // In small parts, so the progress moves and a later part failing doesn't undo what was done.
                for (part in keys.chunked(DELETE_PART)) {
                    val r = g.mail.delete(part.map { it.substringBefore('/') to it.substringAfter('/') })
                    val bad = r.failed.mapTo(HashSet()) { "${it.account}/${it.id}" }
                    left -= part.filter { it !in bad }.toSet()
                    MailDeletion.hidden.update { it - bad }
                    deleted += r.deleted
                    failed += r.failed
                    MailDeletion.progress.update { p -> p?.copy(first = p.first + part.size) }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // 409: a mailbox added in Bichon's own page, whose password the server doesn't have yet.
                if (e is HttpException && e.code == 409) {
                    val picked = left.map { it.substringBefore('/') }.toSet()
                    needPassword = _state.value.status?.accounts?.firstOrNull { it.id in picked && !it.deletesOnServer }?.id ?: picked.first()
                } else error = e.message ?: "Couldn't delete"
            } finally {
                MailDeletion.hidden.update { it - left }
                MailDeletion.progress.value = null
                MailDeletion.finished.value = MailDeletion.Result(deleted, left, needPassword, deleteSummary(deleted, left.size, failed, error, needPassword != null))
            }
        }
    }

    /** Saves a mailbox's password so deleting reaches the mail server, then deletes what was picked. */
    fun savePasswordAndDelete(account: String, password: String) {
        viewModelScope.launch {
            try {
                g.mail.setPassword(account, password)
                val keys = _state.value.retry.toList()
                dismissPassword()
                delete(keys)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _state.update { it.copy(message = e.message ?: "That password didn't work") }
            }
        }
    }
}

/** How many emails go in one request. */
private const val DELETE_PART = 10

/** The deletion running now, kept outside the screen so it carries on when you leave it. */
object MailDeletion {
    /** What became of it: how many are gone, the emails still there, and the mailbox whose password is needed first. */
    data class Result(val deleted: Int, val kept: Set<String>, val needPassword: String?, val message: String?)

    var job: Job? = null
    val progress = MutableStateFlow<Pair<Int, Int>?>(null)
    val finished = MutableStateFlow<Result?>(null)
    /** Emails being deleted or deleted since the app started ("account/id"): not shown, whatever the server still lists. */
    val hidden = MutableStateFlow<Set<String>>(emptySet())
}

/** What to say after deleting, with [left] emails still there; null when only the password question is left. */
internal fun deleteSummary(deleted: Int, left: Int, failed: List<MailDeleteFail>, error: String?, needPassword: Boolean): String? {
    val why = error ?: failed.firstOrNull()?.error
    return when {
        why == null && needPassword && deleted == 0 -> null
        why == null -> if (deleted == 1) "Email deleted" else "$deleted emails deleted"
        deleted == 0 -> "Couldn't delete: $why"
        else -> "$deleted deleted, $left couldn't be: $why"
    }
}
