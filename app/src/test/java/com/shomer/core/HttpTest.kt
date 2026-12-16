package com.shomer.core

import com.shomer.core.web.Http
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream

class HttpTest {
    private fun parse(s: String) = Http.read(ByteArrayInputStream(s.toByteArray()), "1.2.3.4")

    @Test fun parsesRequestWithBodyAndCookie() {
        val r = parse("POST /api/login?x=1 HTTP/1.1\r\nHost: car\r\nCookie: a=1; shomer=abc\r\nContent-Length: 14\r\n\r\n{\"pin\":\"1234\"}")
        assertEquals("POST", r.method)
        assertEquals("/api/login", r.path)
        assertEquals("abc", r.cookie("shomer"))
        assertEquals("{\"pin\":\"1234\"}", r.bodyText)
    }

    @Test(expected = Http.BadRequest::class) fun rejectsHugeBody() {
        parse("POST / HTTP/1.1\r\nContent-Length: 999999\r\n\r\n")
    }

    @Test(expected = Http.BadRequest::class) fun rejectsHugeHeader() {
        parse("GET / HTTP/1.1\r\nX: " + "a".repeat(Http.MAX_HEADER + 10) + "\r\n\r\n")
    }

    @Test(expected = Http.BadRequest::class) fun rejectsGarbage() {
        parse("hello\r\n\r\n")
    }
}
