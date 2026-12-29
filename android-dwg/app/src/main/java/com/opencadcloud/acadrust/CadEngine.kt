package com.opencadcloud.acadrust

internal object CadEngine {
    init { System.loadLibrary("cad_core") }
    // Synchronous only. The native packet expires on return from render.
    internal fun readLarge(fd: Int, headroom: Long = 768L shl 20, render: (java.nio.ByteBuffer) -> String) =
        renderLarge(fd, headroom, render)
    external fun blockPenCatalog(fd: Int): ByteArray
    external fun blockDraftCatalog(fd: Int): ByteArray
    external fun blockTableCatalog(fd: Int): ByteArray
    external fun blockNoteCatalog(fd: Int): ByteArray
    private external fun renderLarge(fd: Int, headroom: Long, render: (java.nio.ByteBuffer) -> String): String
    external fun importPlan(data: ByteArray, editBudget: IntArray = IntArray(7)): ByteArray?
    external fun simplePlan(data: ByteArray): ByteArray
    external fun catalog(data: ByteArray, operation: Int): ByteArray
    external fun externalLineCatalog(data: ByteArray): ByteArray?
    external fun externalPenCatalog(data: ByteArray): ByteArray?
    external fun externalBoxCatalog(data: ByteArray): ByteArray?
    external fun externalTableCatalog(data: ByteArray): ByteArray?
    external fun table(data: ByteArray, payload: ByteArray): ByteArray
    external fun dimension(data: ByteArray, payload: ByteArray): ByteArray
    external fun cloudBatch(data: ByteArray, payload: ByteArray): ByteArray
    external fun boxChange(data: ByteArray, payload: ByteArray): ByteArray
    external fun boxBatch(data: ByteArray, payload: ByteArray): ByteArray
    external fun planPath(data: ByteArray, payload: ByteArray): ByteArray
    external fun penBatch(data: ByteArray, payload: ByteArray): ByteArray
    external fun externalPens(data: ByteArray, payload: ByteArray): ByteArray?
    external fun externalBoxes(data: ByteArray, payload: ByteArray, change: Boolean): ByteArray?
    external fun externalClouds(data: ByteArray, payload: ByteArray): ByteArray?
    external fun externalDimensions(data: ByteArray, payload: ByteArray): ByteArray?
    external fun externalPaths(data: ByteArray, payload: ByteArray, visibleLayer: Long = 0L): ByteArray?
    external fun externalTables(data: ByteArray, payload: ByteArray): ByteArray?
    external fun appendBlock(
        source: Int, target: Int, xy: DoubleArray?, color: Int, payload: ByteArray?, kind: Int, handle: Long,
        visibleLayer: Long = 0L,
    )
    external fun externalLine(data: ByteArray, xy: DoubleArray, color: Int): ByteArray?
    external fun changeExternalLine(
        data: ByteArray, operation: Int, handle: Long, xy: DoubleArray, color: Int,
        visibleLayer: Long = 0L,
    ): ByteArray?
    external fun draftLine(data: ByteArray, xy: DoubleArray, color: Int): ByteArray
    external fun changePlanLine(data: ByteArray, operation: Int, handle: Long, xy: DoubleArray, color: Int): ByteArray
}
