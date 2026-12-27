package com.hulicode.feature.agent.presentation.memorymgmt

import androidx.compose.runtime.Composable
import androidx.hilt.navigation.compose.hiltViewModel
import com.hulicode.feature.agent.presentation.memorymgmt.component.MemoryManagementSection
import com.hulicode.feature.settings.plugin.MemoryManagementContribution
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class MemoryManagementContributionImpl @Inject constructor() : MemoryManagementContribution {

    @Composable
    override fun Section() {
        val viewModel: MemoryManagementViewModel = hiltViewModel()
        MemoryManagementSection(viewModel)
    }
}
