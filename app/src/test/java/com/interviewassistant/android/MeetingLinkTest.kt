package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MeetingLinkTest {
    @Test fun recognizesOfficialMeetingHostsAndSubdomains() {
        assertEquals(MeetingPlatform.TENCENT, MeetingLink.parse("https://meeting.tencent.com/dm/abc")?.platform)
        assertEquals(MeetingPlatform.FEISHU, MeetingLink.parse("https://vc.feishu.cn/j/123")?.platform)
        assertEquals(MeetingPlatform.DINGTALK, MeetingLink.parse("https://h5.dingtalk.com/meeting/abc")?.platform)
        assertEquals(MeetingPlatform.ZOOM, MeetingLink.parse("https://us04.zoom.us/j/123")?.platform)
    }

    @Test fun acceptsSafeUnknownHttpsAndNormalizesInternationalHost() {
        val link = MeetingLink.parse("https://例子.测试:443/会议?id=1")

        assertEquals(MeetingPlatform.UNKNOWN, link?.platform)
        assertEquals("xn--fsqu00a.xn--0zwm56d", link?.host)
        assertEquals(443, link?.port)
        assertTrue(link?.uri.toString().contains("xn--fsqu00a.xn--0zwm56d"))
    }

    @Test fun rejectsExecutableSchemesMalformedHostsAndInvalidPorts() {
        listOf("javascript:alert(1)", "file:///etc/passwd", "content://private", "intent://host/path",
            "http://meeting.tencent.com/1", "https://user:pass@example.com/", "https://example.com:99999/",
            "https://example.com:999999999999999999999/")
            .forEach { assertFalse("$it should be rejected", MeetingLink.parse(it)?.let { true } ?: false) }
    }

    @Test fun hostSuffixMustEndAtDomainBoundary() {
        assertEquals(MeetingPlatform.UNKNOWN, MeetingLink.parse("https://notzoom.us/j/123")?.platform)
        assertEquals(MeetingPlatform.UNKNOWN, MeetingLink.parse("https://zoom.us.attacker.example/j/123")?.platform)
    }
}
