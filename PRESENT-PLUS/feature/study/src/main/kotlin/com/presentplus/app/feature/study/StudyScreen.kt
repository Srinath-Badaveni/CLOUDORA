package com.presentplus.app.feature.study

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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.presentplus.app.core.common.DateTimeUtils
import com.presentplus.app.core.designsystem.components.PresentCard
import com.presentplus.app.core.designsystem.components.PresentProgressBar
import com.presentplus.app.core.designsystem.components.PresentSectionHeader
import com.presentplus.app.core.designsystem.components.PresentStatusBadge
import com.presentplus.app.core.designsystem.components.PresentTopBar
import com.presentplus.app.core.designsystem.theme.PresentSpacing
import com.presentplus.app.core.designsystem.theme.PresentTheme
import com.presentplus.app.domain.model.CareerApplication
import com.presentplus.app.domain.model.StudyProgress
import com.presentplus.app.domain.repository.KnowledgeRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class StudyCareerUiState(
    val studyItems: List<StudyProgress> = emptyList(),
    val applications: List<CareerApplication> = emptyList()
)

@HiltViewModel
class StudyViewModel @Inject constructor(
    private val knowledgeRepository: KnowledgeRepository
) : ViewModel() {

    val uiState: StateFlow<StudyCareerUiState> = combine(
        knowledgeRepository.observeStudyProgress(),
        knowledgeRepository.observeCareerApplications()
    ) { study, apps ->
        StudyCareerUiState(studyItems = study, applications = apps)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), StudyCareerUiState())

    fun addStudyTopic(subject: String, topic: String, minutes: Int, mastery: Int) {
        viewModelScope.launch {
            knowledgeRepository.saveStudyProgress(
                StudyProgress(subject = subject, topic = topic, totalMinutes = minutes, masteryPercent = mastery.coerceIn(0, 100))
            )
        }
    }

    fun deleteStudyTopic(item: StudyProgress) {
        viewModelScope.launch { knowledgeRepository.deleteStudyProgress(item) }
    }

    fun addCareerApp(company: String, role: String, status: String) {
        viewModelScope.launch {
            knowledgeRepository.saveCareerApplication(
                CareerApplication(
                    company = company,
                    role = role,
                    status = status,
                    appliedDateIso = DateTimeUtils.todayIsoDate()
                )
            )
        }
    }

    fun deleteCareerApp(app: CareerApplication) {
        viewModelScope.launch { knowledgeRepository.deleteCareerApplication(app) }
    }
}

@Composable
fun StudyScreen(
    onNavigateBack: () -> Unit,
    viewModel: StudyViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = PresentTheme.colors
    var selectedTab by remember { mutableIntStateOf(0) }
    var showAddStudy by remember { mutableStateOf(false) }
    var showAddCareer by remember { mutableStateOf(false) }
    var subject by remember { mutableStateOf("") }
    var topic by remember { mutableStateOf("") }
    var company by remember { mutableStateOf("") }
    var role by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("APPLIED") }

    Scaffold(
        containerColor = colors.background,
        topBar = {
            PresentTopBar(
                title = "Study & Career",
                onNavigateBack = onNavigateBack,
                actions = {
                    IconButton(onClick = { if (selectedTab == 0) showAddStudy = true else showAddCareer = true }) {
                        Icon(Icons.Rounded.Add, contentDescription = "Add", tint = colors.primaryText)
                    }
                }
            )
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
                Row(horizontalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                    FilterChip(selected = selectedTab == 0, onClick = { selectedTab = 0 }, label = { Text("Study Tracker") })
                    FilterChip(selected = selectedTab == 1, onClick = { selectedTab = 1 }, label = { Text("Career Pipeline") })
                }
            }

            if (selectedTab == 0) {
                item { PresentSectionHeader(title = "Subjects & Topics", actionLabel = "Add", onActionClick = { showAddStudy = true }) }
                items(state.studyItems, key = { "study_${it.id}" }) { item ->
                    PresentCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("${item.subject}: ${item.topic}", style = MaterialTheme.typography.titleSmall, color = colors.primaryText)
                                Text("${item.totalMinutes} min • ${item.masteryPercent}% mastery", style = MaterialTheme.typography.bodySmall, color = colors.secondaryText)
                            }
                            IconButton(onClick = { viewModel.deleteStudyTopic(item) }) {
                                Icon(Icons.Rounded.Delete, contentDescription = "Delete", tint = colors.secondaryText)
                            }
                        }
                        Spacer(modifier = Modifier.height(PresentSpacing.sm))
                        PresentProgressBar(progress = item.masteryPercent / 100f)
                    }
                }
            } else {
                item { PresentSectionHeader(title = "Job Applications", actionLabel = "Add", onActionClick = { showAddCareer = true }) }
                items(state.applications, key = { "app_${it.id}" }) { app ->
                    PresentCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(app.role, style = MaterialTheme.typography.titleSmall, color = colors.primaryText)
                                Text("${app.company} • ${app.appliedDateIso}", style = MaterialTheme.typography.bodySmall, color = colors.secondaryText)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                PresentStatusBadge(text = app.status, color = colors.primary)
                                IconButton(onClick = { viewModel.deleteCareerApp(app) }) {
                                    Icon(Icons.Rounded.Delete, contentDescription = "Delete", tint = colors.secondaryText)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAddStudy) {
        AlertDialog(
            onDismissRequest = { showAddStudy = false },
            title = { Text("Log Study Topic") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                    OutlinedTextField(value = subject, onValueChange = { subject = it }, label = { Text("Subject") }, singleLine = true)
                    OutlinedTextField(value = topic, onValueChange = { topic = it }, label = { Text("Topic") }, singleLine = true)
                }
            },
            confirmButton = {
                TextButton(
                    enabled = subject.isNotBlank() && topic.isNotBlank(),
                    onClick = {
                        viewModel.addStudyTopic(subject.trim(), topic.trim(), 30, 50)
                        subject = ""
                        topic = ""
                        showAddStudy = false
                    }
                ) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showAddStudy = false }) { Text("Cancel") } }
        )
    }

    if (showAddCareer) {
        AlertDialog(
            onDismissRequest = { showAddCareer = false },
            title = { Text("Track Application") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                    OutlinedTextField(value = company, onValueChange = { company = it }, label = { Text("Company") }, singleLine = true)
                    OutlinedTextField(value = role, onValueChange = { role = it }, label = { Text("Role") }, singleLine = true)
                    Row(horizontalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                        listOf("APPLIED", "INTERVIEW", "OFFER").forEach { s ->
                            FilterChip(selected = status == s, onClick = { status = s }, label = { Text(s) })
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = company.isNotBlank() && role.isNotBlank(),
                    onClick = {
                        viewModel.addCareerApp(company.trim(), role.trim(), status)
                        company = ""
                        role = ""
                        showAddCareer = false
                    }
                ) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showAddCareer = false }) { Text("Cancel") } }
        )
    }
}
