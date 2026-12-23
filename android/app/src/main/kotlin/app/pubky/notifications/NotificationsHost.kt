package app.pubky.notifications

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pubky.account.ReturnEffect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** How many of [notifications] are new, for the badge. */
@Composable
fun newNotifications(notifications: Notifications?): Int =
    notifications?.state?.collectAsStateWithLifecycle()?.value?.unreadCount ?: 0

/** The viewer's own; null in a build that does not show them. */
val LocalNotifications = staticCompositionLocalOf<Notifications?> { null }

/**
 * What the shell does for [notifications] whatever screen is open, as iOS's `MainView`: loads them for the badge, and on each return to
 * the front asks how far they were read elsewhere. It also keeps the type filter over process death, which [notifications] do not outlive.
 */
@Composable
fun NotificationsHost(notifications: Notifications) {
    var filter by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(notifications) {
        filter?.let(notifications::filter)
        notifications.onAppear()
        notifications.state.map { it.typeFilter }.distinctUntilChanged().collect { filter = it }
    }
    ReturnEffect { notifications.syncLastRead() }
}
