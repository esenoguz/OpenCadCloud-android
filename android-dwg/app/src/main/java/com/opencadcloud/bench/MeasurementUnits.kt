package com.opencadcloud.bench

object MeasurementUnits {
    data class Display(val code: Int, val factor: Double)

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
