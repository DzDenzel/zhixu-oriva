package com.planlock.app.plugin;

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
                    "92:70:60:2B:17:33:20:CE:46:AD:93:06:EE:F9:63:CB:C0:47:32:6C:77:9D:8D:95:93:36:FE:BB:A6:D3:2E:C1",
                    "C6:86:AA:38:B5:4F:17:A8:14:4B:A4:7C:22:2E:02:A2:4E:4B:FD:77:B8:C1:42:76:1B:6A:F6:5B:36:FA:37:96"));

    private PluginTrustAnchors() {}
}
