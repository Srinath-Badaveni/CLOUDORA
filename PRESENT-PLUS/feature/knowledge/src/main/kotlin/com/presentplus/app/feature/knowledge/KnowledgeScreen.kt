package com.presentplus.app.feature.knowledge

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.MenuBook
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.presentplus.app.core.common.DateTimeUtils
import com.presentplus.app.core.designsystem.components.PresentCard
import com.presentplus.app.core.designsystem.components.PresentEmptyState
import com.presentplus.app.core.designsystem.components.PresentStatusBadge
import com.presentplus.app.core.designsystem.components.PresentTopBar
import com.presentplus.app.core.designsystem.theme.PresentSpacing
import com.presentplus.app.core.designsystem.theme.PresentTheme
import com.presentplus.app.domain.model.Note
import com.presentplus.app.domain.repository.KnowledgeRepository
import com.presentplus.app.domain.repository.LifeAndSystemRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class KnowledgeViewModel @Inject constructor(
    private val knowledgeRepository: KnowledgeRepository,
    private val lifeRepository: LifeAndSystemRepository
) : ViewModel() {

    val searchQuery = MutableStateFlow("")

    val notes: StateFlow<List<Note>> = combine(
        knowledgeRepository.observeNotes(),
        searchQuery
    ) { list, q ->
        val trimmed = q.trim().lowercase()
        if (trimmed.isEmpty()) list
        else list.filter { it.title.lowercase().contains(trimmed) || it.content.lowercase().contains(trimmed) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun saveNote(title: String, content: String, noteType: String) {
        viewModelScope.launch {
            knowledgeRepository.saveNote(Note(title = title, content = content, noteType = noteType))
            lifeRepository.incrementAchievement("NOTE_ARCHITECT")
        }
    }

    fun togglePin(note: Note) {
        viewModelScope.launch { knowledgeRepository.togglePin(note) }
    }

    fun deleteNote(note: Note) {
        viewModelScope.launch { knowledgeRepository.deleteNote(note) }
    }
}

@Composable
fun KnowledgeScreen(
    onNavigateBack: () -> Unit,
    viewModel: KnowledgeViewModel = hiltViewModel()
) {
    val notes by viewModel.notes.collectAsStateWithLifecycle()
    val query by viewModel.searchQuery.collectAsStateWithLifecycle()
    val colors = PresentTheme.colors
    var showAdd by remember { mutableStateOf(false) }
    var title by remember { mutableStateOf("") }
    var content by remember { mutableStateOf("") }
    var noteType by remember { mutableStateOf("NOTE") }

    Scaffold(
        containerColor = colors.background,
        topBar = { PresentTopBar(title = "Notes & Knowledge", onNavigateBack = onNavigateBack) },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { showAdd = true },
                containerColor = colors.primary,
                contentColor = colors.onPrimary
            ) {
                Icon(Icons.Rounded.Add, contentDescription = "New note")
            }
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(PresentSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(PresentSpacing.md)
        ) {
            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { viewModel.searchQuery.value = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("Search notes, journal, checklists...") },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp)
                )
            }

            if (notes.isEmpty()) {
                item {
                    PresentEmptyState(
                        icon = Icons.Rounded.MenuBook,
                        title = "Your Offline Knowledge Base",
                        description = "Capture notes, daily journal entries, and checklists locally.",
                        actionLabel = "Write Note",
                        onAction = { showAdd = true }
                    )
                }
            } else {
                items(notes, key = { it.id }) { note ->
                    PresentCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                PresentStatusBadge(text = note.noteType, color = colors.secondary)
                                Text(
                                    text = "  ${note.title}",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = colors.primaryText,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Row {
                                IconButton(onClick = { viewModel.togglePin(note) }) {
                                    Icon(
                                        Icons.Rounded.PushPin,
                                        contentDescription = "Pin",
                                        tint = if (note.isPinned) colors.primary else colors.secondaryText
                                    )
                                }
                                IconButton(onClick = { viewModel.deleteNote(note) }) {
                                    Icon(Icons.Rounded.Delete, contentDescription = "Delete", tint = colors.secondaryText)
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = note.content,
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.secondaryText,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = DateTimeUtils.formatDateTime(note.updatedAt),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.secondaryText
                        )
                    }
                }
            }
        }
    }

    if (showAdd) {
        AlertDialog(
            onDismissRequest = { showAdd = false },
            title = { Text("New Note") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                        listOf("NOTE", "JOURNAL", "CHECKLIST").forEach { t ->
                            FilterChip(selected = noteType == t, onClick = { noteType = t }, label = { Text(t) })
                        }
                    }
                    OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("Title") }, singleLine = true)
                    OutlinedTextField(value = content, onValueChange = { content = it }, label = { Text("Content") }, minLines = 3)
                }
            },
            confirmButton = {
                TextButton(
                    enabled = title.isNotBlank(),
                    onClick = {
                        viewModel.saveNote(title.trim(), content.trim(), noteType)
                        title = ""
                        content = ""
                        showAdd = false
                    }
                ) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showAdd = false }) { Text("Cancel") } }
        )
    }
}
