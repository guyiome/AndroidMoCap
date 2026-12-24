package com.guyiome.androidmocap.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.guyiome.androidmocap.R
import com.guyiome.androidmocap.tracking.EYE_SMOOTHING_MS
import kotlin.math.roundToInt

/**
 * Catégorie dédiée aux fonctionnalités expérimentales -- une des six catégories de
 * [SettingsScreen] (refonte des menus, regroupement par intention utilisateur).
 *
 * - **Expressions apprises** : clins d'oeil, joues, langue et bouche lus par nos propres réseaux, voir
 *   `LearnedFaceTracker`. Pas de calibration.
 * - **Détection de la langue tirée** : cascade à 3 étages, injectée dans les données réseau une fois
 *   calibrée -- voir `AppSettingsStore.tongueOutDetectionEnabled`. Masquée quand les expressions
 *   apprises sont actives : elles la remplacent, la régler n'aurait aucun effet.
 */
@Composable
fun ExperimentalFeaturesScreen(
    uiState: MainUiState,
    onClose: () -> Unit,
    onSetLearnedExpressionsEnabled: (Boolean) -> Unit,
    onSetEyeSmoothingLevel: (Int) -> Unit,
    onSetTongueOutDetectionEnabled: (Boolean) -> Unit,
    onOpenTongueCalibration: () -> Unit,
) {
    BackHandler(onBack = onClose)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.92f))
            .blockClicksBehind()
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.experimental_features_title),
                    color = Color.White,
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onClose) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.cd_back),
                        tint = Color.White,
                        modifier = Modifier.size(28.dp),
                    )
                }
            }

            Spacer(Modifier.height(16.dp))
            ExperimentalSwitch(
                title = stringResource(R.string.experimental_learned_expressions_title),
                description = stringResource(R.string.experimental_learned_expressions_description),
                checked = uiState.learnedExpressionsEnabled,
                onCheckedChange = onSetLearnedExpressionsEnabled,
            )
            if (uiState.learnedExpressionsEnabled) {
                Spacer(Modifier.height(12.dp))
                Text(
                    stringResource(R.string.experimental_eye_smoothing, uiState.eyeSmoothingLevel, EYE_SMOOTHING_MS.size),
                    color = Color.White,
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    stringResource(R.string.experimental_eye_smoothing_description),
                    color = Color.White.copy(alpha = 0.7f),
                    style = MaterialTheme.typography.bodySmall,
                )
                ValueSlider(
                    value = uiState.eyeSmoothingLevel.toFloat(),
                    onValueChange = { onSetEyeSmoothingLevel(it.roundToInt()) },
                    valueRange = 1f..EYE_SMOOTHING_MS.size.toFloat(),
                    steps = EYE_SMOOTHING_MS.size - 2,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                Spacer(Modifier.height(24.dp))
                ExperimentalSwitch(
                    title = stringResource(R.string.experimental_tongue_detection_title),
                    description = stringResource(R.string.experimental_tongue_detection_description),
                    checked = uiState.tongueOutDetectionEnabled,
                    onCheckedChange = onSetTongueOutDetectionEnabled,
                )
                if (uiState.tongueOutDetectionEnabled) {
                    // Activée mais pas calibrée (jamais, ou calibration d'une ancienne version écartée) :
                    // sans ce message, la langue ne bouge plus et rien ne dit pourquoi.
                    if (!uiState.tongueReferencesCalibrated) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            stringResource(R.string.experimental_tongue_not_calibrated),
                            color = Color(0xFFFFB74D),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = onOpenTongueCalibration, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.experimental_tongue_calibration_button))
                    }
                }
            }
        }
    }
}

@Composable
private fun ExperimentalSwitch(title: String, description: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = Color.White, style = MaterialTheme.typography.titleMedium)
            Text(description, color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
