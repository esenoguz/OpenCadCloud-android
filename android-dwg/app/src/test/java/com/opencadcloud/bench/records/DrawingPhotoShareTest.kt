package com.opencadcloud.bench

import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DrawingPhotoShareTest {
    @Test fun overlappingGroupsAndCompanyNeverRepeatRecipientsOrIncludeSender() {
        val data = JSONObject("""{"roleLabels":{"engineer":"Engineer"},"users":[
            {"id":"blocked","name":"Blocked","company":"A","role":"engineer","chatBlocked":true},
            {"id":"own","name":"Own","company":"A","role":"engineer"},
            {"id":"1","name":"One","company":"A","role":"engineer"},
            {"id":"2","name":"Two","company":"B","role":"engineer"},
            {"id":"3","name":"Three","company":"A","role":"other"},
            {"id":"4","name":"Four","company":"B","role":"other"}]}""")
        val people = photoRecipients(data,"own")
        assertEquals("Engineer", people.first().group)
        val audience = listOf(PhotoAudience("user","1","One"),
            PhotoAudience("role","engineer","Engineer"), PhotoAudience("company","A","A"))
        assertEquals(listOf("1","2","3"), photoAudience(people,audience).map { it.id })
        assertTrue(photoAudience(people, emptyList()).isEmpty())
    }

    @Test fun photoAnchorSurvivesPanAndScaleChanges() {
        val t = DrawingTransform(1600, 1000, 3f, .3f, -.5f)
        val w = drawingPhotoPoint(t, "1024:2048:800", 925f, 720f)!!
        val shot = DrawingPhoto("id",w.x,w.y,"local")
        val spot = drawingPhotoSpots("1024:2048:800",listOf(shot)).single()
        val p = t.screen(spot.point)
        assertEquals(925.0,p.x,1e-6)
        assertEquals(720.0,p.y,1e-6)
        assertNull(drawingPhotoPoint(t, "0:0:0", 925f, 720f))
    }

    @Test fun uploadTwoPhotosToOnePrivateConversationOnlyAfterBothUploads() {
        val posts = mutableListOf<JSONObject>()
        var uploads = 0
        var fail = false
        val client = GatewayClient("https://test.invalid") { url ->
            object : HttpURLConnection(url) {
                val body = ByteArrayOutputStream()
                override fun connect() {}
                override fun disconnect() {}
                override fun usingProxy() = false
                override fun getOutputStream() = body
                override fun getResponseCode() = 200
                override fun getInputStream(): java.io.InputStream {
                    assertEquals("project",getRequestProperty("X-OpenCadCloud-Project"))
                    val result = when (url.path) {
                        "/api/direct-channels" -> {
                            assertEquals("peer", JSONObject(body.toString()).getString("user"))
                            JSONObject().put("id","private")
                        }
                        "/api/upload-queue" -> {
                            val ticket = JSONObject(body.toString())
                            assertEquals("private", ticket.getString("resource"))
                            assertEquals("channel", ticket.getString("scope"))
                            JSONObject().put("id","ticket")
                        }
                        "/api/upload-queue/ticket" -> JSONObject().put("status","ready")
                        "/api/attachments/binary" -> {
                            if (fail) throw java.io.IOException()
                            assertEquals(3,body.size())
                            JSONObject().put("id","pic${++uploads}")
                        }
                        "/api/messages" -> {
                            posts.add(JSONObject(body.toString()))
                            JSONObject().put("id",1)
                        }
                        else -> error(url.path)
                    }
                    return result.toString().byteInputStream()
                }
            }
        }
        val file = File.createTempFile("phototest", ".jpg")
        try {
            file.writeBytes(byteArrayOf(1,2,3))
            client.sendPhotos("project","peer",listOf(file,file)) { true }
            val post = posts.single()
            assertEquals("private", post.getString("channel"))
            val images = post.getJSONArray("attachments")
            assertEquals(2,images.length())
            assertEquals("pic2",images.getJSONObject(1).getString("id"))
            fail = true
            assertTrue(runCatching { client.sendPhotos("project","peer",listOf(file)) { true } }.isFailure)
            assertEquals(1,posts.size)
        } finally { file.delete() }
    }
}
