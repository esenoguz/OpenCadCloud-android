package com.opencadcloud.bench

internal object CadFixtures {
    init { System.loadLibrary("cad_core") }
    external fun sample(): ByteArray
    external fun blank(): ByteArray
}
