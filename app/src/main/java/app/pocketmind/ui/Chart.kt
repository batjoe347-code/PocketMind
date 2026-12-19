package app.pocketmind.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private class ChartData(val title: String, val unit: String, val xs: List<Long>, val ys: List<Double>)

private fun parse(json: String): ChartData? = runCatching {
    val o = JSONObject(json)
    val x = o.getJSONArray("x"); val y = o.getJSONArray("y")
    val n = minOf(x.length(), y.length())
    ChartData(o.optString("title"), o.optString("unit"), (0 until n).map { x.getLong(it) }, (0 until n).map { y.getDouble(it) })
}.getOrNull()?.takeIf { it.ys.size >= 2 }

private fun num(v: Double) = when {
    v >= 1000 -> "%,.0f".format(Locale.US, v)
    v >= 1 -> "%,.2f".format(Locale.US, v)
    else -> "%.4g".format(Locale.US, v)
}

/** A price chart drawn in the conversation from a market source's CHART line (no chart library). */
@Composable
fun ChartCard(json: String) {
    val d = remember(json) { parse(json) } ?: run { Text("(chart unavailable)", fontSize = 12.sp); return }
    val up = d.ys.last() >= d.ys.first()
    val line = if (up) Color(0xFF2E9E5B) else Color(0xFFD64545)
    val spanDays = (d.xs.last() - d.xs.first()) / 86_400_000.0
    val df = SimpleDateFormat(if (spanDays < 2) "HH:mm" else if (spanDays < 400) "MMM d" else "MMM yyyy", Locale.getDefault())
    val min = d.ys.min(); val max = d.ys.max()
    val change = (d.ys.last() - d.ys.first()) / d.ys.first() * 100
    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.padding(vertical = 4.dp).widthIn(max = 340.dp)) {
        Column(Modifier.padding(12.dp)) {
            Text(d.title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Text("${num(d.ys.last())} ${d.unit}  ${"%+.2f".format(Locale.US, change)}%", color = line, fontSize = 13.sp)
            Spacer(Modifier.height(6.dp))
            Canvas(Modifier.fillMaxWidth().height(140.dp)) {
                val range = (max - min).takeIf { it > 0 } ?: 1.0
                val t0 = d.xs.first().toDouble(); val tr = (d.xs.last() - d.xs.first()).toDouble().takeIf { it > 0 } ?: 1.0
                fun pt(i: Int) = Offset(((d.xs[i] - t0) / tr * size.width).toFloat(), (size.height - (d.ys[i] - min) / range * size.height).toFloat())
                val path = Path().apply { moveTo(pt(0).x, pt(0).y); for (i in 1 until d.ys.size) lineTo(pt(i).x, pt(i).y) }
                val fill = Path().apply { addPath(path); lineTo(size.width, size.height); lineTo(0f, size.height); close() }
                drawPath(fill, line.copy(alpha = 0.12f))
                drawPath(path, line, style = Stroke(width = 2.dp.toPx()))
                drawLine(Color.Gray.copy(alpha = 0.3f), Offset(0f, size.height), Offset(size.width, size.height))
            }
            Row(Modifier.fillMaxWidth()) {
                Text(df.format(Date(d.xs.first())), fontSize = 11.sp, modifier = Modifier.weight(1f))
                Text("low ${num(min)} · high ${num(max)}", fontSize = 11.sp, modifier = Modifier.weight(2f))
                Text(df.format(Date(d.xs.last())), fontSize = 11.sp)
            }
        }
    }
}
