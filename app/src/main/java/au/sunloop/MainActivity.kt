package au.sunloop

import android.app.Activity
import android.content.Context
import android.graphics.*
import android.os.Bundle
import android.view.View
import android.widget.*
import org.json.JSONObject
import java.io.InputStream
import java.net.Socket
import java.net.URL
import java.time.*
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import kotlin.concurrent.thread

data class Hour(val temp: Double, val rain: Int, val cloud: Int, val day: Boolean, val storm: Boolean)

// Brisbane. Hourly values: Open-Meteo.
fun hourly(): List<Hour> {
    val url = URL("https://api.open-meteo.com/v1/forecast?latitude=-27.47&longitude=153.03" +
        "&hourly=temperature_2m,precipitation_probability,cloud_cover,is_day,weather_code" +
        "&timezone=Australia%2FBrisbane&forecast_days=1")
    val c = url.openConnection().apply { connectTimeout = 15000; readTimeout = 15000 }
    val h = JSONObject(c.getInputStream().bufferedReader().readText()).getJSONObject("hourly")
    fun a(k: String) = h.getJSONArray(k)
    return (0 until a("temperature_2m").length()).map {
        Hour(a("temperature_2m").getDouble(it), a("precipitation_probability").optInt(it),
            a("cloud_cover").optInt(it), a("is_day").optInt(it) == 1, a("weather_code").optInt(it) >= 95)
    }
}

// Official BOM town forecast from the anonymous FTP feed (passive mode).
fun bom(): String = Socket("ftp.bom.gov.au", 21).use { s ->
    s.soTimeout = 15000
    val input = s.getInputStream().bufferedReader()
    fun reply(): String {
        var l = input.readLine() ?: error("BOM closed the connection")
        while (!l.matches(Regex("\\d{3} .*"))) l = input.readLine() ?: error("BOM closed the connection")
        check(l[0] < '4') { l }
        return l
    }
    fun send(cmd: String): String { s.getOutputStream().write("$cmd\r\n".toByteArray()); return reply() }
    reply(); send("USER anonymous"); send("PASS guest@example.com"); send("TYPE I")
    val n = Regex("\\d+").findAll(send("PASV").substringAfter('(')).map { it.value.toInt() }.toList()
    Socket(s.inetAddress, n[4] * 256 + n[5]).use { d ->
        d.soTimeout = 15000
        send("RETR /anon/gen/fwo/IDQ11295.xml")
        parse(d.getInputStream())
    }
}

fun Element.all(tag: String): List<Element> =
    getElementsByTagName(tag).let { l -> (0 until l.length).map { l.item(it) as Element } }

fun parse(stream: InputStream): String {
    val root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(stream).documentElement
    val area = root.all("area").first { it.getAttribute("aac") == "QLD_PT001" }
    return area.all("forecast-period").take(4).joinToString("\n\n") { p ->
        val v = (p.all("element") + p.all("text")).associate { it.getAttribute("type") to it.textContent }
        val date = LocalDate.parse(p.getAttribute("start-time-local").take(10))
        val temps = listOfNotNull(
            v["air_temperature_minimum"]?.let { "min $it°" },
            v["air_temperature_maximum"]?.let { "max $it°" }).joinToString(", ")
        "${date.dayOfWeek.name.lowercase().replaceFirstChar { it.uppercase() }}: $temps\n" +
            "${v["precis"].orEmpty()} Rain ${v["probability_of_precipitation"] ?: "not given"}"
    }
}

class Loop(context: Context) : View(context) {
    var hours = listOf<Hour>()
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, w)

    // Midnight at the bottom, noon at the top, like the sun's path.
    override fun onDraw(c: Canvas) {
        val mid = width / 2f
        val r = width * .36f
        val box = RectF(mid - r, mid - r, mid + r, mid + r)
        p.style = Paint.Style.STROKE
        hours.forEachIndexed { i, h ->
            val start = 90f + i * 15f
            val heat = ((h.temp - 10) / 25).coerceIn(0.0, 1.0).toFloat()
            p.strokeWidth = width * .09f
            p.color = Color.HSVToColor(floatArrayOf(220 * (1 - heat), .75f, if (h.day) 1f else .55f))
            c.drawArc(box, start, 14f, false, p)
            p.strokeWidth = width * .025f
            p.color = Color.argb(h.rain * 255 / 100, 70, 160, 255)
            if (h.storm) p.color = Color.YELLOW
            val o = RectF(box).apply { inset(-width * .07f, -width * .07f) }
            c.drawArc(o, start, 14f, false, p)
        }
        p.style = Paint.Style.FILL
        p.textAlign = Paint.Align.CENTER
        val now = LocalTime.now(ZoneId.of("Australia/Brisbane"))
        val h = hours.getOrNull(now.hour)
        p.color = Color.WHITE
        p.textSize = width * .14f
        c.drawText(h?.let { "${Math.round(it.temp)}°" } ?: "…", mid, mid, p)
        p.textSize = width * .045f
        if (h != null) c.drawText("Rain ${h.rain}%, cloud ${h.cloud}%", mid, mid + width * .09f, p)
        val a = Math.toRadians(90 + (now.hour + now.minute / 60.0) * 15)
        c.drawCircle(mid + r * Math.cos(a).toFloat(), mid + r * Math.sin(a).toFloat(), width * .02f, p)
    }
}

class MainActivity : Activity() {
    private lateinit var loop: Loop
    private lateinit var text: TextView

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        loop = Loop(this)
        text = TextView(this).apply { textSize = 17f; setPadding(48, 24, 48, 48) }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            addView(loop); addView(text)
        }
        setContentView(ScrollView(this).apply { addView(column) })
    }

    override fun onResume() { super.onResume(); refresh() }

    private fun refresh() {
        text.text = "Loading Brisbane forecast"
        thread {
            val h = runCatching { hourly() }
            val b = runCatching { bom() }
            runOnUiThread {
                loop.hours = h.getOrDefault(emptyList())
                text.text = b.getOrElse { "Couldn't reach BOM. Reopen the app to try again." } +
                    (if (h.isFailure) "\n\nCouldn't load the hourly ring." else "") +
                    "\n\nDaily forecast: Bureau of Meteorology. Hourly ring: Open-Meteo.com."
            }
        }
    }
}
