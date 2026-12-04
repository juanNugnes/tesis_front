package com.juan.habitos.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.juan.habitos.R
import com.juan.habitos.ui.theme.AppColors

@Composable
fun ModeraStartupScreen() {
    Box(
        modifier = Modifier.fillMaxSize().background(AppColors.Background),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(R.drawable.modera_logo),
            contentDescription = "Moderá",
            modifier = Modifier.size(224.dp),
            contentScale = ContentScale.Fit,
        )
    }
}
