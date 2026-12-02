package com.planlock.app.plugin;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.planlock.common.BusinessException;
import com.planlock.common.ErrorCode;
import com.planlock.common.GlobalExceptionHandler;
import com.planlock.common.auth.AuthInterceptor;
import com.planlock.common.auth.JwtUtil;
import com.planlock.common.web.WebConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PluginCacheServiceTest {
    private static final String CATALOG = "https://catalog.example.org/catalog.json";
    private static final String ENTRY = """
            {"plugins":[{"id":"focus-advice","version":"0.1.0","artifact":"plugin-focus-advice-0.1.0.pljs"}]}
            """;
    private static final String REQUEST = """
            {"pluginId":"focus-advice","sourceId":"official","catalogUrl":"https://catalog.example.org/catalog.json"}
            """;
    @TempDir Path directory;

    @Test
    void authenticatedCallerCachesTrustedSignedPackageAndCanDownloadIdenticalBytes() throws Exception {
        Path signed = Path.of("../plugins/official/plugin-focus-advice-0.1.0.pljs");
        var service = service(ENTRY, signed);
        var jwt = new JwtUtil("f37-plugin-cache-test-secret-32bytes", 30);
        var mvc = MockMvcBuilders.standaloneSetup(new PluginCatalogController(directory.toString(), service))
                .setControllerAdvice(new GlobalExceptionHandler())
                .addMappedInterceptors(new String[]{WebConfig.PLUGIN_CACHE_SYNC_PATH}, new AuthInterceptor(jwt))
                .build();

        mvc.perform(post(WebConfig.PLUGIN_CACHE_SYNC_PATH).contentType(MediaType.APPLICATION_JSON).content(REQUEST))
                .andExpect(jsonPath("$.code").value(ErrorCode.UNAUTHORIZED.getCode()));
        var response = mvc.perform(post(WebConfig.PLUGIN_CACHE_SYNC_PATH)
                        .header("Authorization", "Bearer " + jwt.generate(5L, null))
                        .contentType(MediaType.APPLICATION_JSON).content(REQUEST))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.cached").value(true))
                .andExpect(jsonPath("$.data.version").value("0.1.0"))
                .andExpect(jsonPath("$.data.contractVersion").value(2))
                .andExpect(jsonPath("$.data.entryPoint").value("entryPoint"))
                .andExpect(jsonPath("$.data.requiredCapabilities[0]").value("QUERY_TODAY"))
                .andReturn().getResponse();
        String url = new ObjectMapper().readTree(response.getContentAsString()).path("data").path("downloadUrl").asText();
        assertThat(mvc.perform(get(url)).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray())
                .isEqualTo(Files.readAllBytes(signed));
        assertStagingEmpty();

        String downgradedCatalog = """
                {"plugins":[{"id":"focus-advice","version":"0.1.0","contractVersion":2,"entryPoint":"entryPoint",
                "requiredCapabilities":["FEEDBACK"],"artifact":"plugin-focus-advice-0.1.0.pljs"}]}
                """;
        assertThatThrownBy(() -> service(downgradedCatalog, signed).sync(request(CATALOG)))
                .isInstanceOf(BusinessException.class);
        assertStagingEmpty();
    }

    @Test
    void unsignedPackageAndOverLimitDownloadBothLeaveNoPublishedFilesOrTemporaryFiles() throws Exception {
        Path unsigned = directory.resolve("unsigned-fixture.zip");
        try (var out = new ZipOutputStream(Files.newOutputStream(unsigned))) {
            for (String name : new String[]{"plugin.json", "index.js"}) {
                out.putNextEntry(new ZipEntry(name));
                out.write(1);
                out.closeEntry();
            }
        }
        assertThatThrownBy(() -> service(ENTRY, unsigned).sync(request(CATALOG))).isInstanceOf(BusinessException.class);
        var overflow = new PluginCacheService(directory, Map.of("official", CATALOG), new ObjectMapper(),
                (uri, output, limit) -> {
                    if (CATALOG.equals(uri.toString())) {
                        output.write(ENTRY.getBytes(StandardCharsets.UTF_8));
                        return;
                    }
                    output.write(1);
                    throw new IOException("download exceeded " + limit + " bytes");
                });
        assertThatThrownBy(() -> overflow.sync(request(CATALOG))).isInstanceOf(BusinessException.class);
        try (var children = Files.list(directory.resolve("official"))) {
            assertThat(children.map(Path::getFileName).map(Path::toString).toList()).containsExactly(".incoming");
        }
        assertStagingEmpty();
    }

    @Test
    void untrustedUrlsAndNonPublicDnsResultsAreRejected() throws Exception {
        assertThatThrownBy(() -> service(ENTRY, null).sync(request("https://other.example.org/catalog.json")))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service(ENTRY.replace("\"artifact\"", "\"downloadUrl\"")
                        .replace("plugin-focus-advice-0.1.0.pljs", "https://other.example.org/item.pljs"), null)
                .sync(request(CATALOG))).isInstanceOf(BusinessException.class);
        for (String address : new String[]{"127.0.0.1", "10.0.0.1", "169.254.1.2", "100.64.1.2", "::1", "fd00::1", "fe80::1"}) {
            assertThat(PublicPluginDownloads.isPublicAddress(InetAddress.getByName(address))).as(address).isFalse();
        }
        assertThatThrownBy(() -> PublicPluginDownloads.fetch(
                PublicPluginDownloads.publicHttpsUrl("https://127.0.0.1/catalog.json"), null, 1024))
                .isInstanceOf(SecurityException.class);
    }

    private PluginCacheService service(String catalog, Path artifactFile) {
        return new PluginCacheService(directory, Map.of("official", CATALOG), new ObjectMapper(),
                (uri, output, limit) -> {
                    if (CATALOG.equals(uri.toString())) {
                        output.write(catalog.getBytes(StandardCharsets.UTF_8));
                    } else {
                        Files.copy(artifactFile, output);
                    }
                });
    }

    private static PluginCacheService.Request request(String catalog) {
        return new PluginCacheService.Request("official", "focus-advice", catalog);
    }

    private void assertStagingEmpty() throws IOException {
        try (var stage = Files.list(directory.resolve("official/.incoming"))) {
            assertThat(stage.count()).isZero();
        }
    }
}
