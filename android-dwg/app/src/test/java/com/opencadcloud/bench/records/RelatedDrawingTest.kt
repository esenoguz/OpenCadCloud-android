package com.opencadcloud.bench

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RelatedDrawingTest {
    @Test
    fun cloudCameraFitsBothDevicesAndPreservesCenter() {
        val fields = mutableMapOf("_frame" to "100:200:100")
        captureRecordCamera(fields, DrawingTransform(1600, 800, 4f, -1f, 1f), "A.dwg")
        val camera = recordCamera(fields)!!
        assertEquals(100.0, camera.getDouble("width"), 0.001)
        assertEquals(50.0, camera.getDouble("height"), 0.001)
        val item =
            JSONObject("""{"versionId":"v","drawingName":"A.dwg","x":0.2,"y":0.1}""")
                .put("dwgView", camera)
        val target = PinTarget("uri", "A.dwg", MeasurePoint(150.0, 175.0), cloudPinFields(item))
        val portrait = pinPose(target, "100:200:100", DrawingTransform(800, 1600))!!
        assertEquals(MeasurePoint(0.5, -0.25), portrait.center)
        assertEquals(2f, portrait.zoom)
        assertEquals(4f, pinPose(target, "100:200:100", DrawingTransform(1600, 800))!!.zoom)
    }

    @Test
    fun pinsMatchOnlyOwnDrawingVersionAndAreNotDuplicated() {
        val binding = DraftBinding("local", "revision", "100:200:10")
        val link = mapOf("_project" to "p", "_version" to "v")
        val fields = link + mapOf("_frame" to binding.frame, "_pinX" to "3", "_pinY" to "4")
        val issue = LocalRecord("local", "Issue", fields, "me", "r", "1", "synced")
        val task = issue.copy(kind = "Görev")
        val other = issue.copy(remote = "q", fields = fields + ("_version" to "other"))
        val local = listOf(issue, task, other)
        assertEquals(
            2,
            visibleDrawingPins(binding, link, local, listOf(issue, task), null, emptySet()).size,
        )
        assertTrue(
            visibleDrawingPins(binding, emptyMap(), local, emptyList(), null, emptySet()).isEmpty()
        )
        assertTrue(
            visibleDrawingPins(binding, link, local, emptyList(), null, setOf("Görev", "Issue"))
                .isEmpty()
        )
    }

    @Test
    fun localPinsFollowTheFileAcrossAliasesAndEditsButNotIdenticalCopies() {
        val binding = DraftBinding("first/plan.dwg", "same", "100:200:10")
        val fields = mapOf("_drawingName" to "plan.dwg", "_sourceHash" to binding.revision,
            "_frame" to binding.frame, "_pinX" to "3", "_pinY" to "4")
        val issue = LocalRecord("a", "Issue", fields + ("_drawing" to binding.uri))
        val task = LocalRecord("b", "Görev", fields + ("_drawing" to "second/plan.dwg"))
        fun pins(active: DraftBinding) = visibleDrawingPins(
            active, emptyMap(), listOf(issue, task), emptyList(), null, emptySet(),
        ) { if (it == "provider/first") binding.uri else it }.map { it.record.id }
        assertEquals(listOf("a"), pins(binding))
        assertEquals(listOf("b"), pins(binding.copy(uri = "second/plan.dwg")))
        assertEquals(listOf("a"), pins(binding.copy(uri = "provider/first", revision = "edited")))
        assertTrue(pins(binding.copy(uri = "third/plan.dwg")).isEmpty())
    }

    @Test
    fun cameraAndPinRoundTripAcrossSceneFrames() {
        val t = DrawingTransform(2800, 1760, 13.5f, -1.271f, 2.37f)
        val p = t.model(453f, 825f)
        val fields =
            mutableMapOf(
                "_frame" to "120000:340000:523.5",
                "_pinX" to p.x.toString(),
                "_pinY" to p.y.toString(),
            )
        captureRecordCamera(fields, t, "Plans.dwg")
        val target = PinTarget("local", "Plans.dwg", worldPin(fields)!!, fields)
        val pose = pinPose(target, "120000:340000:523.5", t)!!
        assertEquals(t.zoom, pose.zoom)
        assertEquals(t.model(1400f, 880f).x, pose.center.x, 1e-10)
        assertEquals(t.model(1400f, 880f).y, pose.center.y, 1e-10)
        val moved = pinPose(target, "120010:340050:1047", t)!!
        val scale = moved.zoom * 880
        assertEquals(453.0, 1400 + (moved.point.x - moved.center.x) * scale, 0.0001)
        assertEquals(825.0, 880 - (moved.point.y - moved.center.y) * scale, 0.0001)
        val old = pinPose(target.copy(fields = emptyMap()), "120000:340000:523.5", t)!!
        assertEquals(old.point, old.center)
    }

    @Test
    fun remoteTaskAndIssueUseSameDwgCoordinates() {
        val map = JSONObject("""{"sx":2,"sy":-3,"width":1000,"height":600,"ox":100,"oy":540}""")
        val pin = JSONObject("""{"versionId":"v1","x":0.5,"y":0.25}""")
        val task = JSONObject().put("pin", pin).put("drawingName", "A.dwg")
        val issue = JSONObject(pin.toString()).put("drawingName", "A.dwg")
        for (row in listOf(task, issue)) {
            val fields = cloudPinFields(row)
            assertEquals("v1", fields["_version"])
            assertEquals(MeasurePoint(200.0, 130.0), worldPin(fields, map))
            assertEquals("A.dwg", relatedName(LocalRecord("1", "Issue", fields)))
        }
        assertNull(relatedName(LocalRecord("2", "Görev", emptyMap())))
        assertNull(worldPin(cloudPinFields(task), map.put("sx", 0)))
    }

    @Test
    fun retriesKeepSameEventIdOnlyForSameTextAndAttachments() {
        val draft = mutableMapOf<String, String>()
        val photo = ReplyFile("photo.jpg", "content://one")
        val doc = ReplyFile("site.pdf", "content://two")
        setReplyFiles(draft, listOf(photo, doc))
        assertEquals(listOf(photo, doc), replyFiles(draft))
        val id = replyKey(draft, "ok")
        assertEquals(id, replyKey(draft, "ok"))
        setReplyFiles(draft, listOf(doc))
        assertNotEquals(id, replyKey(draft, "ok"))
        assertNotEquals(replyKey(draft, "ok"), replyKey(draft, "changed"))
    }

    @Test
    fun attachmentOnlyAndMixedRepliesUseEventRoutes() {
        val calls = mutableListOf<Pair<String, JSONObject>>()
        val client =
            GatewayClient("https://test.invalid") { url ->
                object : HttpURLConnection(url) {
                    val body = ByteArrayOutputStream()

                    override fun connect() {}

                    override fun disconnect() {}

                    override fun usingProxy() = false

                    override fun setRequestMethod(m: String) {
                        method = m
                    }

                    override fun getOutputStream() = body

                    override fun getResponseCode() = 200

                    override fun getInputStream(): java.io.InputStream {
                        assertEquals("PATCH", method)
                        calls.add(url.path to JSONObject(body.toString()).getJSONObject("event"))
                        return "{}".byteInputStream()
                    }
                }
            }
        client.restoreSession(
            JSONObject(
                    """{"account":"me","base":"https://test.invalid","csrf":"stub","cookies":[]}"""
                )
                .put("expires", System.currentTimeMillis() + 60000)
                .toString(),
            offline = true,
        )
        val files = listOf(JSONObject().put("id", "a"), JSONObject().put("id", "b"))
        client.appendRecordEvent("Görev", "personal", "t", "", attachments = files)
        client.appendRecordEvent("Issue", "personal", "i", "hello", "v", attachments = files)
        client.appendRecordEvent("Issue", "personal", "s", "ok", attachments = files)
        assertEquals(
            listOf("/api/tasks/t", "/api/versions/v/issues/i", "/api/standalone-issues/s"),
            calls.map { it.first },
        )
        assertEquals("hello", calls[1].second.getString("text"))
        assertTrue(calls.all { it.second.getJSONArray("attachments").length() == 2 })
    }
}
