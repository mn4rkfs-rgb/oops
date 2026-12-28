package com.oops.engine
import android.app.Activity
import android.graphics.*
import android.util.Base64
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import okhttp3.mockwebserver.*
import okio.Buffer
import org.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
class HostActivity : Activity()
@RunWith(AndroidJUnit4::class)
class EngineTest {
  private val inst = InstrumentationRegistry.getInstrumentation()
  private val app = inst.targetContext
  private val bridge = ExtractionBridge(app)
  private val server = MockWebServer()
  private lateinit var screen: ActivityScenario<HostActivity>
  @Before fun setUp() {
    ExtractionRepository(app).root.listFiles()?.forEach { it.deleteRecursively() }
    val png = ByteArrayOutputStream().also { Bitmap.createBitmap(800, 1200, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    server.dispatcher = object : Dispatcher() {
      override fun dispatch(request: RecordedRequest): MockResponse {
        val p = request.path!!
        if (p.contains("c=chapter-403")) return MockResponse().setResponseCode(403)
        if (p.startsWith("/img")) return MockResponse().setBody(Buffer().write(png)).setHeadersDelay(400, TimeUnit.MILLISECONDS)
        val html = if (p == "/series") listOf("13", "12.5", "12").joinToString("") { "<a href=/chapter-$it>Chapter $it</a>" }
          else (1..4).joinToString("") { "<img src='/img?c=${p.drop(1)}&p=$it' width=800 height=1200>" }
        return MockResponse().addHeader("Content-Type", "text/html").setBody("<main>$html</main>")
      }
    }
    server.start()
    screen = ActivityScenario.launch(HostActivity::class.java)
  }
  @After fun tearDown() { bridge.cancel(); screen.close(); server.shutdown() }
  private fun status() = JSONObject(bridge.getStatus())
  private fun waitEnd(seen: MutableList<Int> = mutableListOf()): String {
    repeat(1800) {
      val s = status()
      if (!s.isNull("percent")) seen.add(s.getInt("percent"))
      val state = s.getString("state")
      if (state in listOf("completed", "failed", "cancelled")) return state
      Thread.sleep(100)
    }
    return "timeout"
  }
  @Test fun rangeInBackgroundSavesRealChapters() {
    assertTrue(bridge.startRange(server.url("/series").toString(), 12.0, 13.0))
    UiDevice.getInstance(inst).pressHome()
    val seen = mutableListOf<Int>()
    assertEquals(status().toString(), "completed", waitEnd(seen))
    assertEquals(seen.sorted(), seen)
    assertTrue("no intermediate progress", seen.any { it in 1..99 })
    val all = JSONArray(bridge.getCompletedChapters())
    assertEquals(listOf(12.0, 12.5, 13.0), List(all.length()) { all.getJSONObject(it).getDouble("number") })
    for (i in 0 until all.length()) {
      val c = all.getJSONObject(i)
      assertEquals(4, c.getInt("pageCount"))
      for (n in 0 until 4) {
        val bytes = Base64.decode(bridge.readPage(c.getString("id"), n).substringAfter(','), Base64.DEFAULT)
        assertEquals(800, BitmapFactory.decodeByteArray(bytes, 0, bytes.size).width)
      }
    }
  }
  @Test fun cancelLeavesNoCompletedChapter() {
    assertTrue(bridge.startChapter(server.url("/chapter-1").toString()))
    Thread.sleep(300); bridge.cancel()
    assertEquals("cancelled", waitEnd())
    assertEquals(0, JSONArray(bridge.getCompletedChapters()).length())
  }
  @Test fun forbiddenImageFailsWithDetail() {
    assertTrue(bridge.startChapter(server.url("/chapter-403").toString()))
    assertEquals("failed", waitEnd())
    assertEquals(403, status().getJSONObject("errorDetail").getInt("code"))
    assertEquals(0, JSONArray(bridge.getCompletedChapters()).length())
  }
  @Test fun livePage() {
    val url = InstrumentationRegistry.getArguments().getString("liveUrl")
    Assume.assumeFalse(url.isNullOrBlank())
    assertTrue(bridge.startChapter(url!!))
    assertEquals(status().toString(), "completed", waitEnd())
  }
}
