package app.pubky.home

import androidx.annotation.StringRes

/** What the home screen shows. Copy is a string resource, never a literal. */
data class HomeUiState(@param:StringRes val titleRes: Int)
