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
        fun send(op: String, offset: Int = 0, bytes: String = "", parked: Boolean = true, size: Int = 4) =
            box.handle(Request("POST", "/api/update/$op", mapOf("x-update-id" to id,
                "x-update-size" to size.toString(), "x-update-offset" to offset.toString()),
                bytes.toByteArray(), "phone"), false) { parked }
        fun file(local: Boolean, parked: Boolean) = box.handle(
            Request("GET","/api/update/file", emptyMap(), byteArrayOf(), "local"), local) { parked }
        assertEquals(409, send("begin", parked=false).status)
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
        assertEquals(409, send("finish", parked=false).status)
        assertEquals(200, send("finish").status)
        assertEquals(403, file(false,true).status)
        assertEquals(409, file(true,false).status)
        assertEquals("abcd",file(true,true).file!!.readText())
        id = JSONObject(String(send("begin").body)).getString("id")
        assertEquals(200,send("cancel").status)
        assertEquals("abcd",file(true,true).file!!.readText())
    }
}
