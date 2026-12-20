package nodomain.freeyourgadget.gadgetbridge.activities.notifications.apps

import nodomain.freeyourgadget.gadgetbridge.externalevents.notifications.apps.NotificationAppConfig
import nodomain.freeyourgadget.gadgetbridge.externalevents.notifications.apps.NotificationAppSendState
import nodomain.freeyourgadget.gadgetbridge.externalevents.notifications.apps.NotificationDefaultAction
import nodomain.freeyourgadget.gadgetbridge.test.TestBase
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationAppListViewModelTest : TestBase() {
    private val viewModel by lazy { NotificationAppListViewModel(app) }

    @Test
    fun unconfiguredAppFollowsDefaultAction() {
        assertTrue(viewModel.isSendEnabled(null, NotificationDefaultAction.SEND))
        assertFalse(viewModel.isSendEnabled(null, NotificationDefaultAction.DO_NOT_SEND))
        assertTrue(viewModel.isSendEnabled(NotificationAppConfig("com.example.app"), NotificationDefaultAction.SEND))
        assertFalse(viewModel.isSendEnabled(NotificationAppConfig("com.example.app"), NotificationDefaultAction.DO_NOT_SEND))
    }

    @Test
    fun explicitSendStateOverridesDefaultAction() {
        val always = NotificationAppConfig("com.example.app", sendState = NotificationAppSendState.ALWAYS)
        val never = NotificationAppConfig("com.example.app", sendState = NotificationAppSendState.NEVER)

        assertTrue(viewModel.isSendEnabled(always, NotificationDefaultAction.DO_NOT_SEND))
        assertFalse(viewModel.isSendEnabled(never, NotificationDefaultAction.SEND))
    }
}
