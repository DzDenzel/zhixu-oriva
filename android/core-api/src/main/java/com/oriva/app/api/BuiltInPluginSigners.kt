package com.oriva.app.api

import java.util.Collections

/** Immutable release anchors shared by verification, account sync and data routing. */
object BuiltInPluginSigners {
    val bySource: Map<String, String> = Collections.unmodifiableMap(mapOf(
        "official" to "C5:9E:81:65:8F:31:08:29:B4:23:BE:24:2D:C3:28:B3:76:CB:CE:1B:C6:1C:1F:F2:31:31:61:12:41:2B:8C:44",
        "third-party" to "71:DC:CF:31:C4:2D:EE:68:04:AA:18:20:0C:5B:E1:E3:7B:07:7C:59:9E:54:92:5F:DE:C9:21:F1:6E:4B:EF:67",
        "oriva-community-examples" to "2A:40:62:3D:87:76:CA:F6:51:83:94:8D:CA:16:E4:2F:9A:49:89:F4:83:09:CF:87:0E:79:D6:C5:3F:DE:17:30",
    ))

    fun matches(sourceId: String, signerSha256: String): Boolean = bySource[sourceId] == signerSha256
}
