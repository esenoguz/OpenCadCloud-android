package com.opencadcloud.bench

import com.opencadcloud.acadrust.CadEngine

internal fun checkPlanLineDelete() {
    fun entries(data: ByteArray) = readDraftCatalog(CadEngine.catalog(data, 3).decodeToString(),
        500000.0, 4500000.0, 73.0)
    val old = doubleArrayOf(1.125, 2.25, 3.0, 4.0)
    val first = CadEngine.draftLine(CadFixtures.blank(), old, 7)
    val id = entries(first).single().handle
    val next = doubleArrayOf(.03125, -.03125, 8.125, 9.25)
    val edited = CadEngine.changePlanLine(first, 4, id, next, 3)
    val current = entries(edited).single()
    check(current.handle == id && current.command.color == 3)
    fun rejects(xy: DoubleArray, color: Int) {
        check(runCatching { CadEngine.changePlanLine(edited, 5, id, xy, color) }
            .exceptionOrNull() is IllegalArgumentException)
    }
    rejects(old, 3)
    rejects(next, 7)
    rejects(doubleArrayOf(), 3)
    val deletion = current.command.copy(handle = id, delete = true)
    val payload = deletion.payload(500000.0, 4500000.0, 73.0)
    val xy = checkNotNull(parsePlanLine(payload, id, true))
    check(xy.contentEquals(next))
    val empty = CadEngine.changePlanLine(edited, 5, id, xy, deletion.color)
    CadEngine.simplePlan(empty)
    check(entries(empty).isEmpty() && entries(edited).single().handle == id)
}
