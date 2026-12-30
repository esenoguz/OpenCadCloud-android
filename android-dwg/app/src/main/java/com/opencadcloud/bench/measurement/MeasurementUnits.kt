package com.opencadcloud.bench

import java.text.NumberFormat
import java.util.Locale
import kotlin.math.hypot

object MeasurementUnits {
    const val DEFAULT_PRECISION = 2
    const val MAX_PRECISION = 6

    data class Display(val code: Int, val factor: Double) {
        fun length(value: Double) = value * factor
        fun area(value: Double) = value * factor * factor
    }

    // A save may change both content and model scale, but the document keeps the same URI.
    internal fun sourcePreference(uri: String?): String? =
        uri?.takeIf { it.isNotBlank() }?.let { "source:$it" }

    /** XY is normalized to the scene. Elevations in XYZ1 snap records are already in DWG units. */
    fun spatialDistance(points: List<MeasurePoint>, scale: Double): Double? {
        if (points.size != 2 || !scale.isFinite() || scale <= 0) return null
        val start = points[0].z?.takeIf(Double::isFinite) ?: return null
        val end = points[1].z?.takeIf(Double::isFinite) ?: return null
        return hypot(Measurement.distance(points, scale), end - start).takeIf(Double::isFinite)
    }

    /** UI only. Do not use this formatter for coordinates, DWG payloads or persisted drafts. */
    internal class Formatter(
        private val display: Display,
        precision: Int,
        locale: Locale,
        private val showUnits: Boolean = true,
    ) {
        private val suffix = if (meters(display.code) == null) "" else " " + Measurement.unit(display.code)
        private val numbers = NumberFormat.getNumberInstance(locale).apply {
            isGroupingUsed = false
            maximumFractionDigits = precision.coerceIn(0, MAX_PRECISION)
            minimumFractionDigits = maximumFractionDigits
        }

        private fun format(value: Double?, unit: String): String =
            if (value == null || !value.isFinite()) "—" else numbers.format(value) + if (showUnits) unit else ""

        fun length(value: Double?) = format(value?.let(display::length), suffix)
        fun distance(value: Double) =
            if (display.code == 1) format(display.length(value), "") else length(value)

        fun area(value: Double) = format(display.area(value), if (suffix.isEmpty()) "" else "${suffix}²")
        fun angle(value: Double) = format(value, "°")
    }

    fun meters(code: Int): Double? =
        when (code) {
            1 -> .0254
            2 -> .3048
            3 -> 1609.344
            4 -> .001
            5 -> .01
            6 -> 1.0
            7 -> 1000.0
            8 -> 2.54e-8
            9 -> 2.54e-5
            10 -> .9144
            11 -> 1e-10
            12 -> 1e-9
            13 -> 1e-6
            14 -> .1
            15 -> 10.0
            16 -> 100.0
            17 -> 1e9
            18 -> 149597870700.0
            19 -> 9.4607304725808e15
            20 -> 3.0856775814913673e16
            21 -> 1200.0 / 3937
            22 -> 100.0 / 3937
            23 -> 3600.0 / 3937
            24 -> 6336000.0 / 3937
            else -> null
        }

    fun resolve(dwg: Int, output: Int, unitlessSource: Int): Display {
        val source = if (dwg == 0) unitlessSource else dwg
        val sourceMeters = meters(source) ?: return Display(dwg, 1.0)
        if (output == 0) return Display(source, 1.0)
        val targetMeters = meters(output) ?: return Display(source, 1.0)
        return Display(output, sourceMeters / targetMeters)
    }
}
