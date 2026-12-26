package net.jami.services

import net.jami.model.Media
import org.junit.Assert.assertEquals
import org.junit.Test

class CallServiceAcceptTest {
    @Test
    fun videoWithoutSourceIsAnsweredWithGrantedCamera() {
        val media = CallService.acceptedMedia(listOf(Media.DEFAULT_AUDIO, Media.DEFAULT_VIDEO), true, "camera://1")

        assertEquals(listOf(Media.DEFAULT_AUDIO, Media.DEFAULT_VIDEO.copy(source = "camera://1")), media)
    }

    @Test
    fun videoSourceSelectedByDaemonIsKept() {
        val video = Media.DEFAULT_VIDEO.copy(source = "camera://0")

        val media = CallService.acceptedMedia(listOf(Media.DEFAULT_AUDIO, video), true, "camera://1")

        assertEquals(listOf(Media.DEFAULT_AUDIO, video), media)
    }
}
