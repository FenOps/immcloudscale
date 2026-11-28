package app.immcloudscale.ui.photos

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.immcloudscale.data.backup.PhoneCopies
import app.immcloudscale.data.immich.AssetDto
import app.immcloudscale.data.immich.AssetQuery
import app.immcloudscale.graph
import app.immcloudscale.ui.components.CenteredLoading
import app.immcloudscale.ui.components.EmptyState
import app.immcloudscale.ui.components.ErrorState
import app.immcloudscale.ui.components.Pullable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A photo grid screen with everything around it: pull to refresh, selection mode and its actions,
 * "add to album" and confirmation dialogs, and snackbars. Used by the timeline and every collection.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AssetBrowser(
    vm: AssetListViewModel,
    onOpenViewer: () -> Unit,
    topBar: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    emptyTitle: String = "No photos yet",
    emptyBody: String = "Photos and videos you back up will show up here",
    header: (LazyGridScope.() -> Unit)? = null,
    bottomPadding: PaddingValues = PaddingValues(0.dp),
    onOpenLocal: (() -> Unit)? = null, // opens LocalViewerScreen; else the phone's gallery shows photos not backed up
) {
    val ctx = LocalContext.current
    val g = ctx.graph
    val st by vm.state.collectAsStateWithLifecycle()
    val settings by g.settingsState.collectAsStateWithLifecycle()
    val snack = remember { SnackbarHostState() }
    var explainedLocal by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var albumPicker by remember { mutableStateOf(false) }
    // Phone-only photos moved to the phone's trash (from any screen) leave the timeline at once.
    val trashed by PhoneTrashed.ids.collectAsStateWithLifecycle()
    LaunchedEffect(trashed) { vm.dropLocal(trashed) }
    // Restored from the phone's trash (here or meanwhile on another screen): back in the timeline now.
    val restores by PhoneTrashed.restored.collectAsStateWithLifecycle()
    LaunchedEffect(restores) {
        if (restores != vm.restoresSeen) {
            vm.restoresSeen = restores
            vm.refresh()
        }
    }
    LifecycleResumeEffect(vm) {
        vm.refreshIfStale()
        onPauseOrDispose {}
    }
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmTrash by remember { mutableStateOf(false) }
    var confirmMixed by rememberSaveable { mutableStateOf(false) } // the selection has photos only on this phone
    var collage by remember { mutableStateOf(false) }
    var confirmLock by remember { mutableStateOf(false) }
    val phoneTrash = rememberPhoneTrash()
    // Photos only on this phone, being moved to its trash (with the phone's copies of server photos, when both).
    var trashingLocal by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var afterServer by rememberSaveable { mutableStateOf(false) } // the backed-up ones are already in Trash
    val localTrash = rememberPhoneOnlyTrash { result ->
        val keys = trashingLocal
        trashingLocal = emptyList()
        when (result) {
            TrashResult.Trashed -> {
                PhoneTrashed.add(keys)
                vm.clearSelection()
                scope.launch { snack.showSnackbar(if (keys.size == 1) "Moved to your phone's trash for 30 days" else "${keys.size} moved to your phone's trash for 30 days") }
            }
            TrashResult.Failed -> scope.launch { snack.showSnackbar("Couldn't move to your phone's trash") }
            TrashResult.Cancelled -> if (afterServer) scope.launch { snack.showSnackbar("Kept on your phone. The backed-up ones are in Trash.") }
        }
        afterServer = false
    }
    // Once the server has its photos in Trash: one question from Android for everything that goes on the phone.
    LaunchedEffect(st.phoneCleanup) {
        val chosen = st.phoneCleanup ?: return@LaunchedEffect
        val (local, server) = chosen.partition { it.isLocal }
        val copies = withContext(Dispatchers.IO) { runCatching { PhoneCopies.copiesOf(ctx, server) }.getOrDefault(emptyList()) }
        vm.phoneCleanupStarted()
        trashingLocal = local.map { it.id }
        afterServer = true
        localTrash(copies.map { it.toString() } + local.mapNotNull { it.localUri })
    }
    val anyLocal = st.selected.any { it.startsWith("local:") }
    // Grouping a large library into days takes a moment: done off the main thread.
    val sections by vm.sections.collectAsStateWithLifecycle()

    LaunchedEffect(st.message) { st.message?.let { snack.showSnackbar(it); vm.consumeMessage() } }
    BackHandler(st.selecting) { vm.clearSelection() }

    Scaffold(
        modifier = modifier,
        topBar = {
            if (st.selecting) {
                SelectionTopBar(
                    count = st.selected.size, query = vm.query,
                    onlyDelete = anyLocal,
                    onClose = vm::clearSelection,
                    onShare = {
                        val chosen = st.assets.filter { it.id in st.selected && !it.isLocal }
                        scope.launch { runCatching { shareAssets(ctx, chosen) }.onFailure { snack.showSnackbar(it.message ?: "Couldn't share") } }
                        vm.clearSelection()
                    },
                    onLink = { vm.shareLinkForSelected { shareText(ctx, it) } },
                    onAddToAlbum = { albumPicker = true },
                    onFavorite = { vm.favoriteSelected(!st.assets.filter { it.id in st.selected }.all { it.isFavorite }) },
                    onArchive = { vm.archiveSelected(vm.query != AssetQuery.Archive) },
                    onDelete = {
                        when {
                            vm.query == AssetQuery.Trash -> confirmDelete = true
                            !anyLocal -> confirmTrash = true
                            else -> confirmMixed = true
                        }
                    },
                    onRestore = vm::restoreSelected,
                    onCollage = { collage = true },
                    onLock = { confirmLock = true },
                )
            } else topBar()
        },
        snackbarHost = { SnackbarHost(snack, Modifier.padding(bottomPadding)) },
    ) { pad ->
        PullToRefreshBox(st.refreshing, onRefresh = vm::refresh, modifier = Modifier.fillMaxSize().padding(top = pad.calculateTopPadding())) {
            when {
                st.assets.isEmpty() && st.loading -> CenteredLoading()
                st.assets.isNotEmpty() && sections.isEmpty() -> CenteredLoading() // days not grouped yet (a moment)
                st.assets.isEmpty() && st.error != null -> Pullable { ErrorState(st.error!!, vm::refresh) }
                st.assets.isEmpty() && header == null ->
                    Pullable { EmptyState(Icons.Outlined.PhotoLibrary, emptyTitle, emptyBody) }
                else -> AssetGrid(
                    sections = sections,
                    columns = settings.photoColumns,
                    selected = st.selected,
                    thumbUrl = { it.localUri ?: g.immich.thumbnailUrl(it.id) },
                    onOpen = { a: AssetDto ->
                        if (a.isLocal && onOpenLocal != null) {
                            val local = st.assets.filter { it.isLocal }
                            LocalViewerSession.items = local
                            LocalViewerSession.start = local.indexOfFirst { it.id == a.id }.coerceAtLeast(0)
                            LocalViewerSession.inTrash = false
                            onOpenLocal()
                        } else if (a.isLocal) {
                            // Only on this phone so far: the phone's own viewer shows it.
                            if (!explainedLocal) {
                                explainedLocal = true
                                scope.launch { snack.showSnackbar("Not backed up yet, so it opens in your phone's gallery") }
                            }
                            runCatching {
                                ctx.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse(a.localUri)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                                )
                            }.onFailure { scope.launch { snack.showSnackbar("Couldn't open this photo") } }
                        } else {
                            ViewerSession.open(st.assets.filter { !it.isLocal }, a, vm.query) { upd, removed -> vm.applyEdit(upd, removed) }
                            onOpenViewer()
                        }
                    },
                    onToggle = { a ->
                        if (a.isLocal && !canTrashOnPhone) scope.launch { snack.showSnackbar("This photo is only on your phone. You can select it once it's backed up.") }
                        else vm.toggle(a.id)
                    },
                    onSelectDay = { day ->
                        val ids = day.assets.filter { canTrashOnPhone || !it.isLocal }.map { it.id }
                        if (ids.all { it in st.selected }) ids.forEach(vm::toggle) else vm.selectAll(ids)
                    },
                    onColumnsChange = { c -> scope.launch { g.settings.update { it.copy(photoColumns = c) } } },
                    loadingMore = st.loading && st.assets.isNotEmpty(),
                    onLoadMore = { vm.loadMore() },
                    contentPadding = bottomPadding,
                    header = header,
                    selectLocal = canTrashOnPhone,
                )
            }
        }
    }

    if (albumPicker) AlbumPickerDialog(
        onDismiss = { albumPicker = false },
        onPick = { albumPicker = false; vm.addSelectedToAlbum(it.id) },
        onCreate = { albumPicker = false; vm.newAlbumFromSelected(it) },
    )
    if (collage) AlertDialog(
        onDismissRequest = { collage = false },
        title = { Text("Make a collage?") },
        text = { Text("The ${st.selected.size} photos are put together into one new square picture in your library. The originals stay as they are.") },
        confirmButton = {
            TextButton(onClick = {
                collage = false
                val chosen = st.assets.filter { it.id in st.selected && !it.isLocal }
                vm.clearSelection()
                scope.launch {
                    snack.showSnackbar(runCatching { makeCollage(g, chosen) }.fold({ vm.refresh(); "Collage added to your photos" }, { it.message ?: "Couldn't make the collage" }))
                }
            }) { Text("Make collage") }
        },
        dismissButton = { TextButton(onClick = { collage = false }) { Text("Cancel") } },
    )
    if (confirmLock) AlertDialog(
        onDismissRequest = { confirmLock = false },
        title = { Text("Move ${st.selected.size} to Locked folder?") },
        text = { Text("They're hidden from your timeline, albums, search and other apps, and open only with your PIN (Collections → Locked folder). This phone's copies move to the phone's trash.") },
        confirmButton = {
            TextButton(onClick = {
                confirmLock = false
                val chosen = st.assets.filter { it.id in st.selected && !it.isLocal }
                vm.lockSelected { phoneTrash(chosen) }
            }) { Text("Move to Locked folder") }
        },
        dismissButton = { TextButton(onClick = { confirmLock = false }) { Text("Cancel") } },
    )
    if (confirmTrash) TrashConfirmDialog(st.selected.size, onDismiss = { confirmTrash = false }, onConfirm = {
        confirmTrash = false
        val chosen = st.assets.filter { it.id in st.selected && !it.isLocal }
        vm.trashSelected { phoneTrash(chosen) }
    })
    if (confirmMixed) {
        val chosen = st.assets.filter { it.id in st.selected }
        val local = chosen.filter { it.isLocal }
        val dismiss = { confirmMixed = false }
        if (local.size == chosen.size) ConfirmPhoneTrash(local.size, video = local.singleOrNull()?.isVideo == true, onDismiss = dismiss) {
            confirmMixed = false
            trashingLocal = local.map { it.id }
            localTrash(local.mapNotNull { it.localUri })
        } else ConfirmMixedTrash(chosen.size - local.size, local.size, onDismiss = dismiss) {
            confirmMixed = false
            vm.trashSelectedWithPhone()
        }
    }
    if (confirmDelete) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text("Delete forever?") },
        text = { Text("${st.selected.size} items will be permanently deleted from your server.") },
        confirmButton = { TextButton(onClick = { confirmDelete = false; vm.deleteForeverSelected() }) { Text("Delete") } },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
    )
}

/** Deleting backed-up photos together with ones only on this phone: says where each kind goes. */
@Composable
fun ConfirmMixedTrash(server: Int, local: Int, onDismiss: () -> Unit, onConfirm: () -> Unit) = AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text("Move ${server + local} items to trash?") },
    text = {
        Text(
            "$server backed up: ${if (server == 1) "it goes" else "they go"} to Trash in your library, and you can restore ${if (server == 1) "it" else "them"} for 30 days.\n\n" +
                "$local not backed up: this phone has the only ${if (local == 1) "copy" else "copies"}. ${if (local == 1) "It goes" else "They go"} " +
                "to your phone's trash, and Android deletes ${if (local == 1) "it" else "them"} for good after 30 days.",
        )
    },
    confirmButton = {
        TextButton(onClick = onConfirm, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Move to trash") }
    },
    dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
)
