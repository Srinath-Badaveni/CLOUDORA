package com.presentplus.app.feature.achievements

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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.presentplus.app.core.designsystem.components.PresentCard
import com.presentplus.app.core.designsystem.components.PresentProgressBar
import com.presentplus.app.core.designsystem.components.PresentStatusBadge
import com.presentplus.app.core.designsystem.components.PresentTopBar
import com.presentplus.app.core.designsystem.theme.PresentSpacing
import com.presentplus.app.core.designsystem.theme.PresentTheme
import com.presentplus.app.domain.model.Achievement
import com.presentplus.app.domain.repository.LifeAndSystemRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class AchievementsViewModel @Inject constructor(
    private val lifeRepository: LifeAndSystemRepository
) : ViewModel() {

    val achievements: StateFlow<List<Achievement>> = lifeRepository.observeAchievements()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    init {
        viewModelScope.launch {
            lifeRepository.ensureDefaultAchievements()
        }
    }
}

@Composable
fun AchievementsScreen(
    onNavigateBack: () -> Unit,
    viewModel: AchievementsViewModel = hiltViewModel()
) {
    val achievements by viewModel.achievements.collectAsStateWithLifecycle()
    val colors = PresentTheme.colors

    Scaffold(
        containerColor = colors.background,
        topBar = { PresentTopBar(title = "Achievements", onNavigateBack = onNavigateBack) }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(PresentSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(PresentSpacing.md)
        ) {
            item {
                val unlocked = achievements.count { it.isUnlocked }
                PresentCard {
                    Text(
                        text = "$unlocked / ${achievements.size} Unlocked",
                        style = MaterialTheme.typography.headlineSmall,
                        color = colors.primary
                    )
                    Text(
                        text = "Make Every Day Count through consistent offline habits.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.secondaryText
                    )
                }
            }

            items(achievements, key = { it.code }) { item ->
                val progress = (item.currentValue.toFloat() / item.targetValue.coerceAtLeast(1)).coerceIn(0f, 1f)
                PresentCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(item.title, style = MaterialTheme.typography.titleSmall, color = colors.primaryText)
                            Text(item.description, style = MaterialTheme.typography.bodySmall, color = colors.secondaryText)
                        }
                        PresentStatusBadge(
                            text = if (item.isUnlocked) "Unlocked" else "${item.currentValue}/${item.targetValue}",
                            color = if (item.isUnlocked) colors.success else colors.secondaryText
                        )
                    }
                    Spacer(modifier = Modifier.height(PresentSpacing.sm))
                    PresentProgressBar(
                        progress = progress,
                        color = if (item.isUnlocked) colors.success else colors.primary
                    )
                }
            }
        }
    }
}
