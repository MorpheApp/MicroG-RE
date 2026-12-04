/**
 * SPDX-FileCopyrightText: 2025 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.family.v2.manage.ui

import android.app.Activity
import android.view.View
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import com.google.android.gms.R
import com.google.android.gms.family.model.MemberDataModel
import com.google.android.gms.family.v2.manage.model.FamilyViewModel
import com.google.android.gms.family.v2.manage.model.UiState
import kotlinx.coroutines.launch
import org.microg.gms.family.FamilyRole
import org.microg.gms.profile.Build
import org.microg.gms.ui.AppMaterialTheme

@Composable
fun FamilyActivityScreen(
    viewModel: FamilyViewModel,
    addFragment: (View) -> Unit,
    onBackClick: () -> Unit,
    onMoreClick: ((MemberDataModel, Boolean) -> Unit)? = null
) {
    val uiState by viewModel.uiState.collectAsState()
    val snackHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    FamilyTheme {
        Scaffold(
            snackbarHost = {
                SnackbarHost(hostState = snackHostState) { data ->
                    Snackbar(
                        action = {
                            TextButton(onClick = {
                                scope.launch {
                                    snackHostState.currentSnackbarData?.dismiss()
                                    viewModel.refreshData()
                                }
                            }) {
                                Text(stringResource(R.string.family_management_retry))
                            }
                        }
                    ) {
                        Text(data.visuals.message)
                    }
                }
            }
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
            ) {
                FamilyToolbar(
                    uiState = uiState,
                    currentMember = uiState.currentMember,
                    onBackClick = onBackClick,
                    onMoreClick = onMoreClick
                )
                Box(modifier = Modifier.fillMaxSize()) {
                    val containerId = remember { View.generateViewId() }
                    AndroidView(
                        factory = { context -> FrameLayout(context).apply { id = containerId } },
                        update = { addFragment(it) }
                    )
                    if (uiState.isLoading) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.32f)),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator()
                        }
                    }
                }
            }
        }
    }

    LaunchedEffect(uiState.isError) {
        if (uiState.isError) {
            snackHostState.showSnackbar(context.getString(R.string.family_management_load_error))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FamilyToolbar(
    uiState: UiState,
    currentMember: MemberDataModel?,
    onBackClick: () -> Unit,
    onMoreClick: ((MemberDataModel, Boolean) -> Unit)? = null
) {
    val title = uiState.title
    val showMore = uiState.showMoreAction
    TopAppBar(
        title = { Text(title) },
        navigationIcon = {
            IconButton(onClick = onBackClick) {
                Icon(
                    painter = painterResource(id = R.drawable.ic_arrow_back),
                    contentDescription = stringResource(id = R.string.family_management_toolbar_back)
                )
            }
        },
        actions = {
            currentMember?.let { member ->
                onMoreClick?.let { moreClick ->
                    val action = when (member.role) {
                        FamilyRole.HEAD_OF_HOUSEHOLD.value -> stringResource(R.string.family_management_delete_family_group)
                        FamilyRole.MEMBER.value -> stringResource(R.string.family_management_exit_family_group)
                        else -> null
                    }
                    action?.let { text ->
                        if (showMore) {
                            MoreOptionsMenu(
                                menuItems = listOf(text),
                                member = member,
                                onMenuClick = moreClick
                            )
                        }
                    }
                }
            }
        }
    )
}

@Composable
private fun MoreOptionsMenu(
    menuItems: List<String>,
    member: MemberDataModel,
    onMenuClick: (MemberDataModel, Boolean) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }

    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(
                painter = painterResource(id = R.drawable.ic_more_vert),
                contentDescription = stringResource(id = R.string.family_management_toolbar_more)
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            menuItems.forEach { title ->
                DropdownMenuItem(
                    text = { Text(title) },
                    onClick = {
                        onMenuClick(member, member.role != FamilyRole.HEAD_OF_HOUSEHOLD.value)
                        expanded = false
                    }
                )
            }
        }
    }
}

/**
 * The family screens use the app palette (dynamic color on API 31+) like every other page,
 * with bars on the surface color rather than a per-product brand color.
 */
@Composable
private fun FamilyTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    AppMaterialTheme(darkTheme = darkTheme) {
        val surface = MaterialTheme.colorScheme.surface
        val view = LocalView.current
        val activity = view.context as? Activity
        SideEffect {
            activity?.window?.apply {
                if (Build.VERSION.SDK_INT >= 21) {
                    statusBarColor = surface.toArgb()
                    navigationBarColor = surface.toArgb()
                }
                WindowCompat.getInsetsController(this, decorView).apply {
                    isAppearanceLightStatusBars = !darkTheme
                    isAppearanceLightNavigationBars = !darkTheme
                }
            }
        }
        content()
    }
}
