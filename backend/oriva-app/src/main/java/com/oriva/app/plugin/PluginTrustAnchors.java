package com.oriva.app.plugin;

import java.util.Map;

final class PluginTrustAnchors {
    record Source(String bucket, String catalogUrl, String certSha256, String spkiSha256) {
        boolean trusts(JarSignerVerifier.Signer signer) {
            return certSha256.equals(signer.certSha256())
                    && (spkiSha256 == null || spkiSha256.equals(signer.spkiSha256()));
        }
    }

    static final Map<String, Source> SOURCES = Map.of(
            "official", new Source("official",
                    "https://raw.githubusercontent.com/DzDenzel/zhixu-oriva/main/backend/plugins/official/catalog.json",
                    "C5:9E:81:65:8F:31:08:29:B4:23:BE:24:2D:C3:28:B3:76:CB:CE:1B:C6:1C:1F:F2:31:31:61:12:41:2B:8C:44",
                    "BF:9B:74:F4:36:11:FF:B1:1A:A3:B0:42:CC:67:23:0C:ED:71:29:7B:C4:75:0C:C3:F6:D0:C6:59:2B:2F:8F:CA"),
            "third-party", new Source("third-party", null,
                    "71:DC:CF:31:C4:2D:EE:68:04:AA:18:20:0C:5B:E1:E3:7B:07:7C:59:9E:54:92:5F:DE:C9:21:F1:6E:4B:EF:67", null),
            "oriva-community-examples", new Source("third-party", "https://dzdenzel.github.io/zhixu-oriva/catalog.json",
                    "2A:40:62:3D:87:76:CA:F6:51:83:94:8D:CA:16:E4:2F:9A:49:89:F4:83:09:CF:87:0E:79:D6:C5:3F:DE:17:30",
                    "25:60:28:01:55:E1:92:FB:66:C5:CF:79:1D:BD:1C:0E:E3:89:73:A4:82:DE:8C:19:B0:6A:AE:BE:42:2C:37:20"));

    private PluginTrustAnchors() {}
}
