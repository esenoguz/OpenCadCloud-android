package com.opencadcloud.bench

import org.json.JSONArray
import org.json.JSONObject

internal val penWidths = listOf(13,25,40,70,100)
internal data class PenStroke(val color: Int, val points: List<MeasurePoint>, val width: Int = 25) {
    init { require(width in penWidths) }
}

// Test both the sampled points and the segments between them, so a fast
// eraser sweep can hit even a long straight stroke reduced to two vertices.
internal fun PenStroke.hitBy(path: List<MeasurePoint>, radius: Double): Boolean {
    fun near(p: MeasurePoint,a: MeasurePoint,b: MeasurePoint): Boolean {
        val dx=b.x-a.x
        val dy=b.y-a.y
        val l=dx*dx+dy*dy
        val u=if(l==0.0) 0.0 else (((p.x-a.x)*dx+(p.y-a.y)*dy)/l).coerceIn(0.0,1.0)
        val x=p.x-a.x-u*dx
        val y=p.y-a.y-u*dy
        return x*x+y*y <= radius*radius
    }
    fun side(p: MeasurePoint,a: MeasurePoint,b: MeasurePoint) =
        (b.x-a.x)*(p.y-a.y)-(b.y-a.y)*(p.x-a.x)
    for(i in 1 until points.size) {
        val a=points[i-1]
        val b=points[i]
        for(j in path.indices) {
            val c=path[j]
            if(near(c,a,b)) return true
            if(j==0) continue
            val d=path[j-1]
            if(near(a,c,d) || near(b,c,d) ||
                (side(c,a,b)*side(d,a,b)<0 && side(a,c,d)*side(b,c,d)<0)) return true
        }
    }
    return false
}

// Iterative Douglas-Peucker in normalized drawing units. Keep the tolerance tied
// to the capture camera, independent of any subsequent zoom or pan.
internal fun simplifyPen(points: List<MeasurePoint>, tolerance: Double): List<MeasurePoint> {
    if (points.size < 3) return points.toList()
    val keep = BooleanArray(points.size)
    keep[0] = true
    keep[points.lastIndex] = true
    val stack = ArrayDeque<Pair<Int,Int>>()
    stack.add(0 to points.lastIndex)
    while (stack.isNotEmpty()) {
        val (first, last) = stack.removeLast()
        val a = points[first]
        val dx = points[last].x - a.x
        val dy = points[last].y - a.y
        val length2 = dx*dx + dy*dy
        var best = tolerance * tolerance
        var split = -1
        for (i in first+1 until last) {
            val x = points[i].x - a.x
            val y = points[i].y - a.y
            val t = if (length2 == 0.0) 0.0 else ((x*dx+y*dy)/length2).coerceIn(0.0,1.0)
            val distance2 = (x-t*dx)*(x-t*dx)+(y-t*dy)*(y-t*dy)
            if (distance2 > best) { best = distance2; split = i }
        }
        if (split >= 0) {
            keep[split] = true
            stack.add(first to split)
            stack.add(split to last)
        }
    }
    return points.filterIndexed { i, _ -> keep[i] }
}

internal fun penWrites(source: DraftBinding, strokes: List<PenStroke>): List<MarkupWrite> {
    val (x,y,scale) = requireNotNull(source.frame.drawingFrame())
    require(strokes.isNotEmpty())
    return strokes.flatMap { stroke ->
        require(stroke.points.size >= 2)
        // Share only the seam vertex. Never connect two separate pen gestures.
        val limit = DraftTool.POLYLINE.limit
        (0 until stroke.points.lastIndex step limit-1).map { start ->
            val segment = stroke.points.subList(start, minOf(start+limit, stroke.points.size))
            val command = DraftCommand(DraftTool.POLYLINE, segment, color = stroke.color)
            MarkupWrite(doubleArrayOf(0.0,0.0,1.0,1.0), command.payload(x,y,scale) +
                (if (stroke.width == 25) "" else "PEN ${stroke.width}"), stroke.color)
        }
    }
}

internal fun penState(strokes: List<PenStroke>) = JSONObject().put("strokes", JSONArray().also { items ->
    strokes.forEach { items.put(JSONObject().put("color", it.color).put("width", it.width).put("points", DraftSession.points(it.points))) }
})

internal fun restorePen(state: JSONObject?): List<PenStroke> {
    val items = state?.optJSONArray("strokes") ?: return emptyList()
    return (0 until items.length()).map {
        val entry = items.getJSONObject(it)
        PenStroke(entry.getInt("color"), DraftSession.points(entry.getJSONArray("points")),entry.optInt("width",25)).also { stroke ->
            require(stroke.color in markupPalette && stroke.points.size >= 2)
        }
    }
}
