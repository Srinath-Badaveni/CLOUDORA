package com.presentplus.app.feature.travel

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
import androidx.compose.material.icons.rounded.FlightTakeoff
import androidx.compose.material3.AlertDialog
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
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.presentplus.app.core.common.DateTimeUtils
import com.presentplus.app.core.designsystem.components.PresentCard
import com.presentplus.app.core.designsystem.components.PresentEmptyState
import com.presentplus.app.core.designsystem.components.PresentTopBar
import com.presentplus.app.core.designsystem.theme.PresentSpacing
import com.presentplus.app.core.designsystem.theme.PresentTheme
import com.presentplus.app.domain.model.TravelRecord
import com.presentplus.app.domain.repository.LifeAndSystemRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class TravelViewModel @Inject constructor(
    private val lifeRepository: LifeAndSystemRepository
) : ViewModel() {

    val trips: StateFlow<List<TravelRecord>> = lifeRepository.observeTravelRecords()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun addTrip(name: String, destination: String, packingCsv: String, notes: String) {
        viewModelScope.launch {
            val today = DateTimeUtils.todayIsoDate()
            val items = packingCsv.split(",").map { it.trim() }.filter { it.isNotBlank() }
            lifeRepository.saveTravelRecord(
                TravelRecord(
                    tripName = name,
                    destination = destination,
                    startDateIso = today,
                    endDateIso = today,
                    packingItems = items,
                    itineraryNotes = notes
                )
            )
        }
    }

    fun deleteTrip(record: TravelRecord) {
        viewModelScope.launch { lifeRepository.deleteTravelRecord(record) }
    }
}

@Composable
fun TravelScreen(
    onNavigateBack: () -> Unit,
    viewModel: TravelViewModel = hiltViewModel()
) {
    val trips by viewModel.trips.collectAsStateWithLifecycle()
    val colors = PresentTheme.colors
    var showAdd by remember { mutableStateOf(false) }
    var tripName by remember { mutableStateOf("") }
    var destination by remember { mutableStateOf("") }
    var packing by remember { mutableStateOf("Passport, Charger, Medication") }
    var notes by remember { mutableStateOf("") }

    Scaffold(
        containerColor = colors.background,
        topBar = { PresentTopBar(title = "Travel Utilities", onNavigateBack = onNavigateBack) },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { showAdd = true },
                containerColor = colors.primary,
                contentColor = colors.onPrimary
            ) {
                Icon(Icons.Rounded.Add, contentDescription = "Add trip")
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
            if (trips.isEmpty()) {
                item {
                    PresentEmptyState(
                        icon = Icons.Rounded.FlightTakeoff,
                        title = "Offline Trip Planner",
                        description = "Keep packing checklists and itineraries available without internet.",
                        actionLabel = "Plan Trip",
                        onAction = { showAdd = true }
                    )
                }
            } else {
                items(trips, key = { it.id }) { trip ->
                    PresentCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(trip.tripName, style = MaterialTheme.typography.titleMedium, color = colors.primaryText)
                                Text("${trip.destination} • ${trip.startDateIso}", style = MaterialTheme.typography.bodySmall, color = colors.secondaryText)
                            }
                            IconButton(onClick = { viewModel.deleteTrip(trip) }) {
                                Icon(Icons.Rounded.Delete, contentDescription = "Delete", tint = colors.secondaryText)
                            }
                        }
                        if (trip.packingItems.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(PresentSpacing.sm))
                            Text("Packing: ${trip.packingItems.joinToString(" • ")}", style = MaterialTheme.typography.bodySmall, color = colors.primaryText)
                        }
                        if (trip.itineraryNotes.isNotBlank()) {
                            Spacer(modifier = Modifier.height(PresentSpacing.xs))
                            Text(trip.itineraryNotes, style = MaterialTheme.typography.bodySmall, color = colors.secondaryText)
                        }
                    }
                }
            }
        }
    }

    if (showAdd) {
        AlertDialog(
            onDismissRequest = { showAdd = false },
            title = { Text("New Trip") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                    OutlinedTextField(value = tripName, onValueChange = { tripName = it }, label = { Text("Trip name") }, singleLine = true)
                    OutlinedTextField(value = destination, onValueChange = { destination = it }, label = { Text("Destination") }, singleLine = true)
                    OutlinedTextField(value = packing, onValueChange = { packing = it }, label = { Text("Packing items (comma separated)") })
                    OutlinedTextField(value = notes, onValueChange = { notes = it }, label = { Text("Itinerary notes") })
                }
            },
            confirmButton = {
                TextButton(
                    enabled = tripName.isNotBlank() && destination.isNotBlank(),
                    onClick = {
                        viewModel.addTrip(tripName.trim(), destination.trim(), packing, notes.trim())
                        tripName = ""
                        destination = ""
                        notes = ""
                        showAdd = false
                    }
                ) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showAdd = false }) { Text("Cancel") } }
        )
    }
}
