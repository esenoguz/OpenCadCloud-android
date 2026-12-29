package com.opencadcloud.bench

/** Identity includes the exact source revision and normalization frame; never replay onto another DWG. */
internal data class DraftBinding(val uri: String, val revision: String, val frame: String)
