package com.opencadcloud.bench

/** Lazy vector submission groups separated by explicit image commands. */
internal class OrderedDrawRuns(private val commands: Iterator<ScenePackets.OrderedCommand>) {
    sealed class Segment {
        class Vectors(val runs: DrawRuns) : Segment()
        class Image(val index: Int) : Segment()
    }
    private var pending: ScenePackets.OrderedCommand? = null
    private var active: DrawRuns? = null
    private fun peek(): ScenePackets.OrderedCommand? {
        if (pending == null && commands.hasNext()) pending = commands.next()
        return pending
    }
    /** Caller must exhaust the previous vector group before advancing. */
    fun next(): Segment? {
        check(active?.hasNext() != true) { "Previous vector group is incomplete" }
        active = null
        val command = peek() ?: return null
        if (command is ScenePackets.OrderedCommand.Image) {
            pending = null
            return Segment.Image(command.index)
        }
        val vectors = object : Iterator<ScenePackets.Packet> {
            override fun hasNext() = peek() is ScenePackets.OrderedCommand.Vector
            override fun next(): ScenePackets.Packet {
                val vector = peek() as? ScenePackets.OrderedCommand.Vector ?: throw NoSuchElementException()
                pending = null
                return vector.packet
            }
        }
        return Segment.Vectors(DrawRuns(vectors).also { active = it })
    }
}
