package com.shomer.core.web

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class UpdateInboxTest {
    @get:Rule val dir = TemporaryFolder()

    @Test fun boundedTransfer() {
        val box = UpdateInbox(dir.root)
        var id = ""
        fun send(op: String, offset: Int = 0, bytes: String = "", allowed: Boolean = true, size: Int = 4) =
            box.handle(Request("POST", "/api/update/$op", mapOf("x-update-id" to id,
                "x-update-size" to size.toString(), "x-update-offset" to offset.toString()),
                bytes.toByteArray(), "phone"), false) { allowed }
        fun file(local: Boolean, allowed: Boolean) = box.handle(
            Request("GET","/api/update/file", emptyMap(), byteArrayOf(), "local"), local) { allowed }
        assertEquals(409, send("begin", allowed=false).status)
        assertEquals(409, send("begin", size=110000000).status)
        val begin = send("begin")
        assertEquals(200, begin.status)
        assertEquals(409, send("chunk",0,"ab").status)
        id = JSONObject(String(begin.body)).getString("id")
        assertEquals(409, send("begin").status)
        assertEquals(409, send("chunk",1,"ab").status)
        assertEquals(200, send("chunk",0,"ab").status)
        assertEquals(409, send("finish").status)
        assertEquals(409, send("chunk",2,"cde").status)
        assertEquals(200, send("chunk",2,"cd").status)
        assertEquals(409, send("finish", allowed=false).status)
        assertEquals(200, send("finish").status)
        assertEquals(403, file(false,true).status)
        assertEquals(409, file(true,false).status)
        assertEquals("abcd",file(true,true).file!!.readText())
        id = JSONObject(String(send("begin").body)).getString("id")
        assertEquals(200,send("cancel").status)
        assertEquals("abcd",file(true,true).file!!.readText())
    }

    @Test fun uploadAndInstallSlotWorkWhenCoreAllows() {
        val box = UpdateInbox(dir.root)
        var id = ""
        fun send(op: String, offset: Int = 0, bytes: String = "", size: Int = 4) =
            box.handle(Request("POST", "/api/update/$op", mapOf("x-update-id" to id,
                "x-update-size" to size.toString(), "x-update-offset" to offset.toString()),
                bytes.toByteArray(), "phone"), false) { true }
        val begin = send("begin")
        assertEquals(200, begin.status)
        id = JSONObject(String(begin.body)).getString("id")
        assertEquals(200, send("chunk", 0, "abcd").status)
        assertEquals(200, send("finish").status)
        val check = box.handle(Request("GET", "/api/update/check", emptyMap(), byteArrayOf(), "local"), true) { true }
        assertEquals(200, check.status)
        val file = box.handle(Request("GET", "/api/update/file", emptyMap(), byteArrayOf(), "local"), true) { true }
        assertEquals(200, file.status)
        assertEquals("abcd", file.file!!.readText())
    }
}
