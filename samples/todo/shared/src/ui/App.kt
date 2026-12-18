package io.github.nailkhaf.todo.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import io.github.nailkhaf.todo.data.MATCH_END
import io.github.nailkhaf.todo.data.MATCH_START
import io.github.nailkhaf.todo.data.Task
import io.github.nailkhaf.todo.data.TaskRepository
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@Composable
fun App(repository: TaskRepository) {
    val tasks by repository.tasks.collectAsState(emptyList())
    var query by rememberSaveable { mutableStateOf("") }
    // A new search per query, its results paired with their query. collectAsState keeps the previous pair until the
    // new one arrives, so the screen shows what was found for `shown`, never an empty search still running.
    val search by remember(query) { repository.search(query).map { query to it } }.collectAsState("" to emptyList())
    val [shown, found] = search
    val searching = shown.isNotEmpty()
    val scope = rememberCoroutineScope()

    // Closing the keyboard, with Back for example, leaves no field focused. snapshotFlow reads the inset, so the
    // keyboard's animation doesn't recompose the screen on every frame.
    val focusManager = LocalFocusManager.current
    val density = LocalDensity.current
    val ime = WindowInsets.ime
    LaunchedEffect(Unit) {
        snapshotFlow { ime.getBottom(density) > 0 }.collect { open -> if (!open) focusManager.clearFocus() }
    }

    // With the keyboard closed, Back leaves the search: the full list and Clear done come back.
    NavigationBackHandler(
        state = rememberNavigationEventState(NavigationEventInfo.None),
        isBackEnabled = query.isNotEmpty(),
        onBackCompleted = { query = "" },
    )

    TodoTheme {
        Scaffold(
            bottomBar = { NewTaskBar(onAdd = { title -> scope.launch { repository.add(title) } }) },
        ) { innerPadding ->
            Column(Modifier.fillMaxSize().padding(innerPadding)) {
                SearchField(
                    query = query,
                    onQueryChange = { query = it },
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, top = 8.dp, end = 16.dp),
                )
                if (searching && found.isNotEmpty()) {
                    Text(
                        text = "${if (found.size == 1) "1 match" else "${found.size} matches"}, best match first",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 20.dp, top = 12.dp, end = 20.dp),
                    )
                }
                // Each mode has its own list, so switching drops the old rows at once instead of fading them out
                // under the new content; rows within a list still animate.
                when {
                    !searching -> LazyColumn(Modifier.weight(1f).padding(top = 4.dp)) {
                        items(tasks, key = { it.id.toString() }) { task ->
                            TaskRow(
                                task = task,
                                title = AnnotatedString(task.title),
                                onToggle = { scope.launch { repository.toggle(task) } },
                                onDelete = { scope.launch { repository.delete(task) } },
                                modifier = Modifier.animateItem(),
                            )
                        }
                        // Clear done deletes every done task, so it shows only while every task is listed.
                        if (tasks.any { it.done }) {
                            item(key = "clear done") {
                                TextButton(
                                    onClick = { scope.launch { repository.clearDone() } },
                                    modifier = Modifier.padding(start = 8.dp, bottom = 16.dp).animateItem(),
                                ) { Text("Clear done") }
                            }
                        }
                    }
                    found.isEmpty() -> NoMatches(
                        query = shown,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 48.dp),
                    )
                    else -> LazyColumn(Modifier.weight(1f).padding(top = 4.dp)) {
                        items(found, key = { it.document.id.toString() }) { item ->
                            TaskRow(
                                task = item.document,
                                title = highlighted(item.title),
                                onToggle = { scope.launch { repository.toggle(item.document) } },
                                onDelete = { scope.launch { repository.delete(item.document) } },
                                modifier = Modifier.animateItem(),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** [title] with the words between [MATCH_START] and [MATCH_END] in bold on the primary container color. */
@Composable
private fun highlighted(title: String): AnnotatedString {
    val colors = MaterialTheme.colorScheme
    val match = SpanStyle(
        fontWeight = FontWeight.Bold,
        color = colors.onPrimaryContainer,
        background = colors.primaryContainer,
    )
    return buildAnnotatedString {
        // The marks come in pairs, so every second part is a matched word.
        for ([index, part] in title.split(MATCH_START, MATCH_END).withIndex()) {
            if (index % 2 == 1) withStyle(match) { append(part) } else append(part)
        }
    }
}

@Composable
private fun SearchField(query: String, onQueryChange: (String) -> Unit, modifier: Modifier = Modifier) {
    val iconColor = MaterialTheme.colorScheme.onSurfaceVariant
    TextField(
        value = query,
        onValueChange = onQueryChange,
        placeholder = { Text("Search tasks") },
        leadingIcon = { SearchIcon(iconColor) },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQueryChange("") }) { ClearIcon(iconColor) }
            }
        },
        singleLine = true,
        shape = CircleShape,
        colors = TextFieldDefaults.colors(
            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
        ),
        modifier = modifier,
    )
}

@Composable
private fun NoMatches(query: String, modifier: Modifier = Modifier) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier,
    ) {
        SearchIcon(MaterialTheme.colorScheme.outline, size = 40.dp)
        Text(
            text = "No tasks match “${query.trim()}”",
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
        )
        Text(
            text = "Each word must start a word in a task's title.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun NewTaskBar(onAdd: (String) -> Unit) {
    var title by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue()) }

    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.windowInsetsPadding(WindowInsets.navigationBars).imePadding()) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 16.dp),
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    placeholder = { Text("New task") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = {
                        onAdd(title.text.trim())
                        title = TextFieldValue()
                    },
                    enabled = title.text.isNotBlank(),
                ) { Text("Add") }
            }
        }
    }
}

/** A task with a checkbox; swiping it away either way deletes it. */
@Composable
private fun TaskRow(
    task: Task,
    title: AnnotatedString,
    onToggle: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state = rememberSwipeToDismissBoxState()
    SwipeToDismissBox(
        state = state,
        backgroundContent = {
            Box(
                contentAlignment = when (state.dismissDirection) {
                    SwipeToDismissBoxValue.StartToEnd -> Alignment.CenterStart
                    else -> Alignment.CenterEnd
                },
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.errorContainer)
                    .padding(horizontal = 24.dp),
            ) { Text("Delete", color = MaterialTheme.colorScheme.onErrorContainer) }
        },
        onDismiss = { onDelete() },
        modifier = modifier,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.background)
                .padding(start = 4.dp, end = 16.dp),
        ) {
            Checkbox(checked = task.done, onCheckedChange = { onToggle() })
            Text(
                text = title,
                textDecoration = if (task.done) TextDecoration.LineThrough else null,
                modifier = Modifier.weight(1f).padding(vertical = 12.dp),
            )
        }
    }
}

@Composable
private fun SearchIcon(color: Color, size: Dp = 24.dp) = LineIcon(size) {
    drawCircle(color = color, radius = 6.5f, center = Offset(10.5f, 10.5f), style = Stroke(width = 2f))
    drawLine(
        color = color,
        start = Offset(15.5f, 15.5f),
        end = Offset(20f, 20f),
        strokeWidth = 2f,
        cap = StrokeCap.Round,
    )
}

@Composable
private fun ClearIcon(color: Color) = LineIcon(24.dp) {
    drawLine(color = color, start = Offset(6f, 6f), end = Offset(18f, 18f), strokeWidth = 2f, cap = StrokeCap.Round)
    drawLine(color = color, start = Offset(18f, 6f), end = Offset(6f, 18f), strokeWidth = 2f, cap = StrokeCap.Round)
}

/** A line icon drawn on a 24 by 24 grid, scaled to [size]: the sample has no icon library. */
@Composable
private fun LineIcon(size: Dp, draw: DrawScope.() -> Unit) = Canvas(Modifier.size(size)) {
    scale(scale = this.size.width / 24f, pivot = Offset.Zero) { draw() }
}
