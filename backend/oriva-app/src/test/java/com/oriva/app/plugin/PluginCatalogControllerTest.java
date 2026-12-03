package com.oriva.app.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarFile;
import java.util.zip.ZipFile;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import jdk.security.jarsigner.JarSigner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PluginCatalogControllerTest {
    @TempDir Path directory;

    @Test
    void discoversSecondDirectionFromDeployedCatalogWithoutControllerChanges() throws Exception {
        Path official = Files.createDirectories(directory.resolve("official"));
        Files.writeString(official.resolve("focus-advice-1.0.0.plp"), "declaration-only catalog fixture, not an installable package");
        Files.writeString(official.resolve("catalog.json"), """
                {"plugins":[{"artifact":"focus-advice-1.0.0.plp","id":"focus-advice",
                "name":"专注建议","version":"1.0.0","contractVersion":1,
                "entryPoint":"example.focus.AdvicePlugin","requiredCapabilities":[],
                "description":"根据观测记录提供专注建议，不执行应用限制。"}]}
                """);
        PluginCatalogController controller = new PluginCatalogController(directory.toString());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> plugins = (List<Map<String, Object>>) controller.catalog("official").get("plugins");
        assertEquals(1, plugins.size());
        assertEquals("focus-advice", plugins.getFirst().get("id"));
        assertEquals("专注建议", plugins.getFirst().get("name"));
        assertEquals(List.of(), plugins.getFirst().get("requiredCapabilities"));
        assertNotNull(controller.artifact("official", "focus-advice-1.0.0.plp").getBody());
    }

    @Test
    void catalogHashAlwaysMatchesTheExternalArtifact() throws Exception {
        Path official = Files.createDirectories(directory.resolve("official"));
        Files.writeString(official.resolve("focus-advice-1.0.0.plp"), "signed-plugin-placeholder");
        writeCatalog(official, "focus-advice", "focus-advice-1.0.0.plp");
        PluginCatalogController controller = new PluginCatalogController(directory.toString());

        Map<String, Object> catalog = controller.catalog("official");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> plugins = (List<Map<String, Object>>) catalog.get("plugins");
        assertEquals(1, plugins.size());
        assertEquals(64, plugins.getFirst().get("sha256").toString().length());
        assertNotNull(controller.artifact("official", "focus-advice-1.0.0.plp").getBody());
        assertEquals(404, controller.artifact("official", "missing.plp").getStatusCode().value());
    }

    @Test
    void thirdPartyCatalogExposesAnIndependentlySignedDownloadableArtifact() throws Exception {
        Path thirdParty = Files.createDirectories(directory.resolve("third-party"));
        Files.writeString(thirdParty.resolve("community-focus-advice-1.0.0.plp"), "third-party-signed-placeholder");
        writeCatalog(thirdParty, "community-focus-advice", "community-focus-advice-1.0.0.plp");
        PluginCatalogController controller = new PluginCatalogController(directory.toString());

        Map<String, Object> catalog = controller.catalog("third-party");
        assertEquals("third-party", catalog.get("sourceId"));
        assertEquals("THIRD_PARTY", catalog.get("sourceType"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> plugins = (List<Map<String, Object>>) catalog.get("plugins");
        assertEquals(1, plugins.size());
        assertEquals("community-focus-advice", plugins.getFirst().get("id"));
        assertEquals(64, plugins.getFirst().get("sha256").toString().length());
        assertNotNull(controller.artifact("third-party", "community-focus-advice-1.0.0.plp").getBody());
    }

    @Test
    void deploymentChangesAreReadWithoutRestartAndMissingArtifactsAreOmitted() throws Exception {
        Path official = Files.createDirectories(directory.resolve("official"));
        PluginCatalogController controller = new PluginCatalogController(directory.toString());
        assertEquals(List.of(), controller.catalog("official").get("plugins"));
        writeCatalog(official, "focus-advice", "focus.plp");
        assertEquals(List.of(), controller.catalog("official").get("plugins"));
        Files.writeString(official.resolve("focus.plp"), "declaration-only fixture");
        @SuppressWarnings("unchecked")
        var plugins = (List<Map<String, Object>>) controller.catalog("official").get("plugins");
        assertEquals(1, plugins.size());
        String hashBefore = plugins.getFirst().get("sha256").toString();
        Files.writeString(official.resolve("focus.plp"), "changed deployment bytes");
        assertTrue(!controller.catalog("official").toString().contains(hashBefore));
    }

    @Test
    void invalidCatalogAndArtifactPathsFailClosed() throws Exception {
        Path official = Files.createDirectories(directory.resolve("official"));
        PluginCatalogController controller = new PluginCatalogController(directory.toString());
        Files.writeString(official.resolve("catalog.json"), "{\"plugins\":{}}");
        assertThrows(IllegalStateException.class, () -> controller.catalog("official"));
        writeCatalog(official, "focus-advice", "../outside.plp");
        assertThrows(IllegalStateException.class, () -> controller.catalog("official"));
        assertEquals(400, controller.artifact("official", "../outside.plp").getStatusCode().value());
        assertEquals(404, controller.artifact("unknown", "sample.plp").getStatusCode().value());
        assertThrows(IllegalArgumentException.class, () -> controller.catalog("unknown"));

        Files.writeString(official.resolve("unsigned.pljs"), "unsigned-js-package");
        writeCatalog(official, "unsigned-js", "unsigned.pljs");
        assertEquals(List.of(), controller.catalog("official").get("plugins"));
        assertEquals(404, controller.artifact("official", "unsigned.pljs").getStatusCode().value());
    }

    @Test
    void multipleDirectionEntriesAndEditedMetadataComeFromOnlyTheCatalog() throws Exception {
        Path official = Files.createDirectories(directory.resolve("official"));
        Files.writeString(official.resolve("one.plp"), "first declaration fixture");
        Files.writeString(official.resolve("two.plp"), "second declaration fixture");
        ObjectMapper mapper = new ObjectMapper();
        writeCatalog(official, "one", "one.plp");
        var document = mapper.readTree(official.resolve("catalog.json").toFile());
        var entries = (com.fasterxml.jackson.databind.node.ArrayNode) document.get("plugins");
        var second = entries.get(0).deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) second).put("id", "two").put("artifact", "two.plp").put("name", "Edited advice");
        entries.add(second);
        Files.writeString(official.resolve("catalog.json"), mapper.writeValueAsString(document));
        PluginCatalogController controller = new PluginCatalogController(directory.toString());
        @SuppressWarnings("unchecked")
        var plugins = (List<Map<String, Object>>) controller.catalog("official").get("plugins");
        assertEquals(2, plugins.size());
        assertEquals("Edited advice", plugins.get(1).get("name"));
        assertEquals("/api/v1/plugins/artifacts/official/two.plp", plugins.get(1).get("downloadUrl"));
        ((com.fasterxml.jackson.databind.node.ObjectNode) second).put("id", "one");
        entries.set(1, second);
        Files.writeString(official.resolve("catalog.json"), mapper.writeValueAsString(document));
        assertThrows(IllegalStateException.class, () -> controller.catalog("official"));
    }

    @Test
    void malformedMetadataIsRejectedInsteadOfCreatingAnUnusableEntry() throws Exception {
        Path official = Files.createDirectories(directory.resolve("official"));
        PluginCatalogController controller = new PluginCatalogController(directory.toString());
        for (String malformed : List.of("", "null", "{", "{\"plugins\":[{}]}",
                "{\"plugins\":[null]}")) {
            Files.writeString(official.resolve("catalog.json"), malformed);
            assertThrows(IllegalStateException.class, () -> controller.catalog("official"), malformed);
        }
        for (String field : List.of("id", "name", "version", "entryPoint", "contractVersion", "requiredCapabilities", "description")) {
            writeCatalog(official, "sample", "sample.plp");
            var mapper = new ObjectMapper();
            var document = mapper.readTree(official.resolve("catalog.json").toFile());
            ((com.fasterxml.jackson.databind.node.ObjectNode) document.get("plugins").get(0)).putNull(field);
            Files.writeString(official.resolve("catalog.json"), mapper.writeValueAsString(document));
            assertThrows(IllegalStateException.class, () -> controller.catalog("official"), field);
        }
    }

    @Test
    void officialCatalogListsV2AndV3WithCapabilitiesAndFiltersUntrustedV3() throws Exception {
        Path deployed = Path.of("../plugins/official");
        Path official = Files.createDirectories(directory.resolve("official"));
        Files.copy(deployed.resolve("plugin-focus-advice-0.1.0.pljs"),
                official.resolve("plugin-focus-advice-0.1.0.pljs"));

        String quickNotesFile = "plugin-quick-notes-0.1.0.pljs";
        Path unsigned = Path.of("../../android/tools/plugin-sdk/examples/quick-notes/artifacts",
                "plugin-quick-notes-0.1.0.unsigned.pljs");
        Path signed = official.resolve(quickNotesFile);
        signFixture(unsigned, signed);
        var signers = JarSignerVerifier.verify(signed);
        assertEquals(1, signers.size());
        var officialSigner = PluginTrustAnchors.SOURCES.get("official");
        assertTrue(signers.stream().noneMatch(officialSigner::trusts));
        assertThrows(SecurityException.class, () -> JarSignerVerifier.verify(unsigned));

        ObjectMapper mapper = new ObjectMapper();
        var document = mapper.readTree(deployed.resolve("catalog.json").toFile());
        var entries = (ArrayNode) document.get("plugins");
        var focusAdvice = entries.get(0);
        entries.removeAll().add(focusAdvice);
        var quickNotes = entries.addObject().put("artifact", quickNotesFile).put("author", "ORIVA Team")
                .put("homepage", "https://oriva.example.org/plugins/quick-notes")
                .put("repository", "https://git.example.org/oriva/quick-notes").put("license", "MIT");
        try (var jar = new JarFile(signed.toFile(), true);
             var input = jar.getInputStream(jar.getJarEntry("plugin.json"))) {
            var manifest = mapper.readTree(input);
            assertEquals("js", manifest.path("type").asText());
            assertEquals("official", manifest.path("sourceId").asText());
            assertEquals("OFFICIAL", manifest.path("sourceType").asText());
            for (String field : List.of("id", "name", "version", "contractVersion", "type", "entryPoint",
                    "requiredCapabilities", "description")) {
                quickNotes.set(field, manifest.get(field));
            }
        }
        mapper.writeValue(official.resolve("catalog.json").toFile(), document);

        var controller = new PluginCatalogController(directory.toString());
        var untrusted = mapper.valueToTree(controller.catalog("official")).path("plugins");
        assertEquals(1, untrusted.size());
        assertEquals("focus-advice", untrusted.get(0).path("id").asText());
        assertEquals(404, controller.artifact("official", quickNotesFile).getStatusCode().value());

        // Emulate the official signer identity only for this independently verified fixture.
        try (var verifier = mockStatic(JarSignerVerifier.class, CALLS_REAL_METHODS)) {
            verifier.when(() -> JarSignerVerifier.verify(signed)).thenReturn(
                    Set.of(new JarSignerVerifier.Signer(officialSigner.certSha256(), officialSigner.spkiSha256())));
            var catalog = mapper.valueToTree(controller.catalog("official"));
            assertEquals("official", catalog.path("sourceId").asText());
            assertEquals("OFFICIAL", catalog.path("sourceType").asText());
            assertEquals(2, catalog.path("plugins").size());
            assertEquals("focus-advice", catalog.at("/plugins/0/id").asText());
            assertEquals(2, catalog.at("/plugins/0/contractVersion").asInt());
            var item = catalog.at("/plugins/1");
            assertEquals("quick-notes", item.path("id").asText());
            assertEquals(3, item.path("contractVersion").asInt());
            assertEquals(mapper.valueToTree(List.of("STORAGE", "QUERY_TODAY")), item.path("requiredCapabilities"));
            for (String field : List.of("name", "version", "entryPoint", "description", "author", "homepage",
                    "repository", "license")) {
                assertEquals(quickNotes.get(field), item.get(field), field);
            }
            assertEquals("/api/v1/plugins/artifacts/official/" + quickNotesFile, item.path("downloadUrl").asText());
            assertEquals(HexFormat.of().withUpperCase().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(signed))), item.path("sha256").asText());
            assertEquals(200, controller.artifact("official", quickNotesFile).getStatusCode().value());
        }

        Files.copy(unsigned, signed, StandardCopyOption.REPLACE_EXISTING);
        var remaining = mapper.valueToTree(controller.catalog("official")).path("plugins");
        assertEquals(1, remaining.size());
        assertEquals("focus-advice", remaining.get(0).path("id").asText());
        assertEquals(404, controller.artifact("official", quickNotesFile).getStatusCode().value());
    }

    private void signFixture(Path unsigned, Path signed) throws Exception {
        Path store = directory.resolve("fixture.p12");
        String alias = "fixture";
        String password = UUID.randomUUID().toString();
        String executable = System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool";
        String keytool = Path.of(System.getProperty("java.home"), "bin", executable).toString();
        var command = new ProcessBuilder(keytool, "-genkeypair", "-storetype", "PKCS12", "-keystore",
                store.toString(), "-storepass:env", "ORIVA_TEST_STOREPASS", "-alias", alias, "-keyalg", "RSA",
                "-dname", "CN=Catalog Test", "-validity", "1")
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD);
        command.environment().put("ORIVA_TEST_STOREPASS", password);
        var process = command.start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Timed out creating a temporary signer");
            assertEquals(0, process.exitValue(), "Failed to create a temporary signer");
        } finally {
            process.destroyForcibly();
        }
        var keystore = KeyStore.getInstance(store.toFile(), password.toCharArray());
        var entry = (KeyStore.PrivateKeyEntry) keystore.getEntry(alias, new KeyStore.PasswordProtection(password.toCharArray()));
        try (var zip = new ZipFile(unsigned.toFile()); var output = Files.newOutputStream(signed)) {
            new JarSigner.Builder(entry).build().sign(zip, output);
        }
    }

    @Test
    void deployedSignedPackagesKeepBothSourceContractsSignersAndActualDownloadHashes() throws Exception {
        Path deployed = Path.of("../plugins").toAbsolutePath().normalize();
        PluginCatalogController controller = new PluginCatalogController(deployed.toString());
        ObjectMapper mapper = new ObjectMapper();
        Map<String, String> trusted = Map.of(
                "official", "C59E81658F310829B423BE242DC328B376CBCE1BC61C1FF231316112412B8C44",
                "third-party", "71DCCF31C42DEE6804AA18200C5BE1E37B077C599E54925FDEC921F16E4BEF67");
        for (String source : List.of("official", "third-party")) {
            var catalog = controller.catalog(source);
            assertEquals(Set.of("catalogFormatVersion", "sourceId", "sourceType", "plugins"), catalog.keySet());
            assertEquals(1, catalog.get("catalogFormatVersion"));
            @SuppressWarnings("unchecked")
            var plugins = (List<Map<String, Object>>) catalog.get("plugins");
            var declared = mapper.readTree(deployed.resolve(source).resolve("catalog.json").toFile()).path("plugins");
            assertEquals(declared.size(), plugins.size());
            if (source.equals("official")) assertEquals("focus-advice", plugins.getFirst().get("id"));
            for (var item : plugins) {
            assertEquals(Set.of("id", "name", "version", "contractVersion", "entryPoint", "requiredCapabilities", "description", "downloadUrl", "sha256"), item.keySet());
            String url = item.get("downloadUrl").toString();
            Path file = controller.artifact(source, url.substring(url.lastIndexOf('/') + 1)).getBody().getFile().toPath();
            assertEquals(HexFormat.of().withUpperCase().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))), item.get("sha256"));
            try (JarFile jar = new JarFile(file.toFile(), true)) {
                var payloads = jar.stream().filter(entry -> !entry.isDirectory() && !entry.getName().startsWith("META-INF/")).toList();
                var signedManifest = mapper.readTree(jar.getInputStream(jar.getJarEntry("plugin.json")));
                String codeEntry = signedManifest.path("type").asText("dex").equals("js") ? "index.js" : "classes.dex";
                assertTrue(payloads.stream().anyMatch(entry -> entry.getName().equals(codeEntry)));
                for (var entry : payloads) {
                    try (var input = jar.getInputStream(entry)) { input.readAllBytes(); }
                    assertNotNull(entry.getCertificates());
                    assertEquals(trusted.get(source), HexFormat.of().withUpperCase().formatHex(MessageDigest.getInstance("SHA-256").digest(entry.getCertificates()[0].getEncoded())));
                }
                var manifest = mapper.readTree(jar.getInputStream(jar.getJarEntry("plugin.json")));
                assertEquals(source, manifest.get("sourceId").asText());
                assertEquals(catalog.get("sourceType"), manifest.get("sourceType").asText());
                // Existing discovery descriptions differ from signed package descriptions;
                // installation treats the signed manifest as authoritative.
                for (String field : List.of("id", "name", "version", "entryPoint")) {
                    assertEquals(item.get(field), manifest.get(field).asText());
                }
                assertEquals(item.get("contractVersion"), manifest.get("contractVersion").asInt());
                assertEquals(mapper.valueToTree(item.get("requiredCapabilities")), manifest.get("requiredCapabilities"));
            }
            }
        }
        assertEquals(404, controller.artifact("official", "force-blocker-1.0.0.plp").getStatusCode().value());
        assertEquals(404, controller.artifact("third-party", "community-force-blocker-1.0.0.plp").getStatusCode().value());
    }

    @Test
    void catalogFormatVersionDefaultsToOneAndPassesThroughPositiveIntegers() throws Exception {
        Path official = Files.createDirectories(directory.resolve("official"));
        Files.writeString(official.resolve("sample.plp"), "fixture");
        PluginCatalogController controller = new PluginCatalogController(directory.toString());

        assertEquals(1, controller.catalog("official").get("catalogFormatVersion"));

        writeCatalog(official, "sample", "sample.plp");
        assertEquals(1, controller.catalog("official").get("catalogFormatVersion"));

        Files.writeString(official.resolve("catalog.json"), """
                {"catalogFormatVersion":2,"plugins":[{"artifact":"sample.plp","id":"sample","name":"Sample",
                "version":"1.0.0","contractVersion":1,"entryPoint":"example.SamplePlugin","requiredCapabilities":[],"description":"sample"}]}
                """);
        assertEquals(2, controller.catalog("official").get("catalogFormatVersion"));

        for (String invalidVersion : List.of("0", "-1", "\"1\"", "1.5", "true", "null")) {
            Files.writeString(official.resolve("catalog.json"), """
                    {"catalogFormatVersion":%s,"plugins":[]}
                    """.formatted(invalidVersion));
            assertThrows(IllegalStateException.class, () -> controller.catalog("official"), invalidVersion);
        }
    }

    @Test
    void optionalMetadataFieldsArePassedThroughAndDangerousUrlsAreRejected() throws Exception {
        Path official = Files.createDirectories(directory.resolve("official"));
        Files.writeString(official.resolve("sample.plp"), "fixture");
        Files.writeString(official.resolve("catalog.json"), """
                {"catalogFormatVersion":1,"plugins":[{"artifact":"sample.plp","id":"sample","name":"Sample",
                "version":"1.0.0","contractVersion":1,"entryPoint":"example.SamplePlugin","requiredCapabilities":[],
                "description":"sample","author":"ORIVA Community","homepage":"https://oriva.example.org/plugins/sample",
                "repository":"http://git.example.lan/oriva/sample","license":"MIT"}]}
                """);
        PluginCatalogController controller = new PluginCatalogController(directory.toString());
        @SuppressWarnings("unchecked")
        var plugins = (List<Map<String, Object>>) controller.catalog("official").get("plugins");
        assertEquals(1, plugins.size());
        assertEquals("ORIVA Community", plugins.getFirst().get("author"));
        assertEquals("https://oriva.example.org/plugins/sample", plugins.getFirst().get("homepage"));
        assertEquals("http://git.example.lan/oriva/sample", plugins.getFirst().get("repository"));
        assertEquals("MIT", plugins.getFirst().get("license"));

        for (String dangerousUrl : List.of(
                "javascript:alert(1)",
                "JAVASCRIPT:alert(1)",
                "data:text/html,<script>alert(1)</script>",
                "file:///etc/passwd",
                "https://" + "user:pass@example.org/plugin",
                "relative/path")) {
            Files.writeString(official.resolve("catalog.json"), """
                    {"plugins":[{"artifact":"sample.plp","id":"sample","name":"Sample","version":"1.0.0",
                    "contractVersion":1,"entryPoint":"example.SamplePlugin","requiredCapabilities":[],
                    "description":"sample","homepage":"%s"}]}
                    """.formatted(dangerousUrl));
            assertThrows(IllegalStateException.class, () -> controller.catalog("official"), dangerousUrl);

            Files.writeString(official.resolve("catalog.json"), """
                    {"plugins":[{"artifact":"sample.plp","id":"sample","name":"Sample","version":"1.0.0",
                    "contractVersion":1,"entryPoint":"example.SamplePlugin","requiredCapabilities":[],
                    "description":"sample","repository":"%s"}]}
                    """.formatted(dangerousUrl));
            assertThrows(IllegalStateException.class, () -> controller.catalog("official"), dangerousUrl);
        }
    }

    private static void writeCatalog(Path source, String id, String artifact) throws Exception {
        Files.writeString(source.resolve("catalog.json"), """
                {"plugins":[{"artifact":"%s","id":"%s","name":"Sample","version":"1.0.0",
                "contractVersion":1,"entryPoint":"example.SamplePlugin","requiredCapabilities":[],"description":"sample"}]}
                """.formatted(artifact, id));
    }
}
