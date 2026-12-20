/*
 *  Copyright (C) 2004-2026 Savoir-faire Linux Inc.
 *
 *  This program is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  This program is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with this program. If not, see <https://www.gnu.org/licenses/>.
 */
package cx.ring.application

import android.app.Application
import com.google.firebase.messaging.RemoteMessage
import net.jami.services.HardwareService
import net.jami.services.NotificationService
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class FirebasePushTest {
    @Test
    fun pongIsHandledBeforeReturningAndNotRepeatedByDiagnostics() {
        val app = spy(JamiApplicationFirebase())
        doReturn(true).`when`(app).bootstrapDaemon(false)
        doReturn(true).`when`(app).isRuntimeReady
        app.mNotificationService = mock(NotificationService::class.java)
        app.hardwareService = mock(HardwareService::class.java)
        for (priority in listOf(RemoteMessage.PRIORITY_HIGH, RemoteMessage.PRIORITY_NORMAL)) {
            val message = mock(RemoteMessage::class.java)
            val data = mapOf("pong" to "true", "to" to "account", "ping_id" to "ping-$priority")
            `when`(message.data).thenReturn(data)
            `when`(message.priority).thenReturn(priority)
            app.onMessageReceived(message, true, false, false)
            verify(app.mNotificationService).processPush(data, priority == RemoteMessage.PRIORITY_HIGH)
            app.processPushDiagnostics(message)
            verifyNoMoreInteractions(app.mNotificationService)
        }
    }
}
