package app.aiyixia.tv

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.aiyixia.Api

sealed class Screen {
    data object Home : Screen()
    data object Search : Screen()
    data object Settings : Screen()
    data object Browse : Screen()
    data class Detail(val item: Api.Item, val from: Screen = Home) : Screen()
}

object Nav {
    var screen by mutableStateOf<Screen>(Screen.Home)
}
