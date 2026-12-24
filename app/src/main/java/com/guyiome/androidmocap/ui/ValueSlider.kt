package com.guyiome.androidmocap.ui

import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier

/**
 * Curseur dont la position suit toujours [value], un réglage enregistré ailleurs.
 *
 * Material 3 1.5 déprécie la forme de `Slider` qui prend directement une valeur, au profit d'un [SliderState]. Recaler cet
 * état à chaque recomposition est exactement ce que l'ancienne forme faisait elle-même.
 */
@Composable
internal fun ValueSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    modifier: Modifier = Modifier,
    steps: Int = 0,
) {
    val state = remember(valueRange, steps) { SliderState(value, steps, valueRange) }
    state.value = value
    Slider(state = state, onValueChange = onValueChange, modifier = modifier)
}
