package com.planlock.app.plugin;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.planlock.common.BusinessException;
import com.planlock.common.ErrorCode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateEncodingException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.jar.JarFile;
import java.util.regex.Pattern;

@Service
public class PluginCacheService {
    private static final long MAX_PACKAGE_BYTES = 25L * 1024 * 1024;
    private static final long MAX_CATALOG_BYTES = 1024L * 1024;
    private static final Pattern PLUGIN_KEY = Pattern.compile("[A-Za-z0-9._-]{1,128}");
    private static final Pattern PLUGIN_VERSION = Pattern.compile("[A-Za-z0-9._+-]{1,128}");
    private static final Pattern PACKAGE_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,122}\\.pljs");

    private final Path pluginDirectory;
    private final Map<String, String> explicitCatalogs;
    private final ObjectMapper json;
    private final Download download;

    @Autowired
    public PluginCacheService(
            @Value("${planlock.plugins.directory:plugins}") String pluginDirectory,
            @Value("${planlock.plugins.cache.official-catalog-url:}") String officialCatalog,
            @Value("${planlock.plugins.cache.third-party-catalog-url:}") String thirdPartyCatalog,
            @Value("${planlock.plugins.cache.community-catalog-url:}") String communityCatalog,
            ObjectMapper json) {
        this(Path.of(pluginDirectory), Map.of("official", officialCatalog, "third-party", thirdPartyCatalog,
                "oriva-community-examples", communityCatalog), json, PublicPluginDownloads::fetch);
    }

    PluginCacheService(Path pluginDirectory, Map<String, String> explicitCatalogs, ObjectMapper json, Download download) {
        this.pluginDirectory = pluginDirectory.toAbsolutePath().normalize();
        this.explicitCatalogs = Map.copyOf(explicitCatalogs);
        this.json = json;
        this.download = download;
    }

    public record Request(String sourceId, String pluginId, String catalogUrl) {}
    public record Result(String sourceId, String pluginId, String version, String sha256, boolean cached,
                         String downloadUrl, Integer contractVersion, String entryPoint,
                         List<String> requiredCapabilities) {}
    private record ValidatedManifest(int contractVersion, String entryPoint, List<String> requiredCapabilities) {}

    @FunctionalInterface
    interface Download {
        void fetch(URI uri, OutputStream output, long maxBytes) throws IOException;
    }

    public Result sync(Request request) {
        if (request == null || request.sourceId() == null || request.pluginId() == null
                || !PLUGIN_KEY.matcher(request.pluginId()).matches()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "插件目录或插件标识无效");
        }
        var source = PluginTrustAnchors.SOURCES.get(request.sourceId());
        if (source == null) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "该插件目录未受信任");
        }
        String explicit = explicitCatalogs.getOrDefault(request.sourceId(), "");
        String catalog = request.catalogUrl();
        if (catalog == null) {
            catalog = explicit.isBlank() ? source.catalogUrl() : explicit;
        }
        if (catalog == null || catalog.isBlank()
                || (!catalog.equals(source.catalogUrl()) && !catalog.equals(explicit))) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "该插件目录地址未受信任");
        }
        try {
            URI catalogUri = PublicPluginDownloads.publicHttpsUrl(catalog);
            JsonNode entry = findEntry(catalogUri, request);
            return cache(catalogUri, source, request, entry);
        } catch (IOException | CertificateEncodingException | IllegalArgumentException | SecurityException error) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "插件缓存失败，请检查目录、包大小和签名");
        }
    }

    private JsonNode findEntry(URI catalogUri, Request request) throws IOException {
        var bytes = new ByteArrayOutputStream();
        download.fetch(catalogUri, bytes, MAX_CATALOG_BYTES);
        JsonNode catalog = readJson(bytes.toByteArray());
        if (catalog.has("sourceId") && !request.sourceId().equals(text(catalog, "sourceId"))) {
            throw new IllegalArgumentException("Unexpected catalog source");
        }
        JsonNode plugins = catalog.path("plugins");
        if (!plugins.isArray()) {
            throw new IllegalArgumentException("Missing plugin list");
        }
        JsonNode match = null;
        for (JsonNode plugin : plugins) {
            if (request.pluginId().equals(text(plugin, "id"))) {
                if (match != null) {
                    throw new IllegalArgumentException("Duplicate plugin");
                }
                match = plugin;
            }
        }
        if (match == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "目录中没有该插件");
        }
        return match;
    }

    private Result cache(URI catalog, PluginTrustAnchors.Source source, Request request, JsonNode entry)
            throws IOException, CertificateEncodingException {
        String version = text(entry, "version");
        if (version == null || !PLUGIN_VERSION.matcher(version).matches()) {
            throw new IllegalArgumentException("Invalid plugin version");
        }
        URI artifact = artifactUrl(catalog, entry);
        String fileName = artifact.getPath().substring(artifact.getPath().lastIndexOf('/') + 1);
        Path root = Files.createDirectories(pluginDirectory).toRealPath();
        Path bucket = ensureChildDirectory(root, source.bucket());
        Path staging = ensureChildDirectory(bucket, ".incoming");
        Path temporary = Files.createTempFile(staging, "plugin-", ".pljs");
        try {
            MessageDigest digest = sha256Digest();
            try (var output = new DigestOutputStream(Files.newOutputStream(temporary), digest)) {
                download.fetch(artifact, output, MAX_PACKAGE_BYTES);
            }
            long packageSize = Files.size(temporary);
            if (packageSize == 0 || packageSize > MAX_PACKAGE_BYTES) {
                throw new IOException("Plugin package exceeds size budget");
            }
            String sha256 = HexFormat.of().withUpperCase().formatHex(digest.digest());
            if (entry.has("sha256") && !sha256.equalsIgnoreCase(text(entry, "sha256"))) {
                throw new SecurityException("Catalog artifact SHA-256 mismatch");
            }
            if (JarSignerVerifier.verify(temporary).stream().noneMatch(source::trusts)) {
                throw new SecurityException("Package signer is not trusted for this source");
            }
            var validated = validateManifest(temporary, entry, request, version, source.bucket());
            String cacheName = sha256 + "-" + fileName;
            Files.move(temporary, bucket.resolve(cacheName), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return new Result(request.sourceId(), request.pluginId(), version, sha256, true,
                    "/api/v1/plugins/artifacts/" + source.bucket() + "/" + cacheName,
                    validated.contractVersion(), validated.entryPoint(), validated.requiredCapabilities());
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static Path ensureChildDirectory(Path parent, String child) throws IOException {
        Path path = Files.createDirectories(parent.resolve(child));
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) || !path.equals(path.toRealPath())) {
            throw new SecurityException("Unsafe plugin cache directory");
        }
        return path;
    }

    private static URI artifactUrl(URI catalog, JsonNode entry) {
        String declaredName = text(entry, "artifact");
        String link = text(entry, "downloadUrl");
        if (link == null) {
            if (declaredName == null || !PACKAGE_NAME.matcher(declaredName).matches()) {
                throw new IllegalArgumentException("Invalid artifact filename");
            }
            link = declaredName;
        }
        URI artifact = PublicPluginDownloads.publicHttpsUrl(catalog.resolve(link).toString());
        String prefix = catalog.resolve(".").getPath();
        String path = artifact.getPath();
        String fileName = path.substring(path.lastIndexOf('/') + 1);
        if (!artifact.getHost().equalsIgnoreCase(catalog.getHost())
                || !(path.equals(prefix + fileName) || path.equals(prefix + "artifacts/" + fileName))
                || !PACKAGE_NAME.matcher(fileName).matches()
                || (declaredName != null && !declaredName.equals(fileName))) {
            throw new IllegalArgumentException("Artifact outside the trusted catalog directory");
        }
        return artifact;
    }

    private ValidatedManifest validateManifest(Path file, JsonNode entry, Request request, String version, String bucket)
            throws IOException {
        try (JarFile jar = new JarFile(file.toFile(), true);
             var input = jar.getInputStream(jar.getJarEntry("plugin.json"))) {
            if (jar.getJarEntry("plugin.json").getSize() > MAX_CATALOG_BYTES) {
                throw new SecurityException("Plugin manifest too large");
            }
            JsonNode manifest = readJson(input.readNBytes((int) MAX_CATALOG_BYTES + 1));
            String expectedType = "official".equals(bucket) ? "OFFICIAL" : "THIRD_PARTY";
            if (!Objects.equals(text(manifest, "id"), request.pluginId())
                    || !Objects.equals(text(manifest, "version"), version)
                    || !Objects.equals(text(manifest, "sourceId"), request.sourceId())
                    || !expectedType.equals(text(manifest, "sourceType"))
                    || !"js".equals(text(manifest, "type"))) {
                throw new SecurityException("Signed manifest does not match catalog entry");
            }
            int contractVersion = manifest.path("contractVersion").asInt(-1);
            String entryPoint = text(manifest, "entryPoint");
            JsonNode capsNode = manifest.get("requiredCapabilities");
            if ((contractVersion != 2 && contractVersion != 3) || entryPoint == null || entryPoint.isBlank()
                    || capsNode == null || !capsNode.isArray()) {
                throw new SecurityException("Signed manifest missing contract metadata");
            }
            List<String> manifestCaps = new ArrayList<>();
            for (JsonNode cap : capsNode) {
                if (!cap.isTextual() || cap.textValue().isBlank()) {
                    throw new SecurityException("Invalid manifest capability");
                }
                manifestCaps.add(cap.textValue());
            }
            if (entry.has("contractVersion") && (!entry.get("contractVersion").isIntegralNumber()
                    || entry.get("contractVersion").asInt() != contractVersion)) {
                throw new SecurityException("Signed contractVersion does not match catalog");
            }
            if (entry.has("entryPoint") && !Objects.equals(entryPoint, text(entry, "entryPoint"))) {
                throw new SecurityException("Signed entryPoint does not match catalog");
            }
            if (entry.has("requiredCapabilities")) {
                JsonNode declared = entry.get("requiredCapabilities");
                if (declared == null || !declared.isArray()) {
                    throw new SecurityException("Invalid catalog capabilities");
                }
                var allowed = new HashSet<String>();
                for (JsonNode item : declared) {
                    if (!item.isTextual() || item.textValue().isBlank()) {
                        throw new SecurityException("Invalid catalog capability");
                    }
                    allowed.add(item.textValue());
                }
                if (!allowed.containsAll(manifestCaps)) {
                    throw new SecurityException("Signed manifest requests capabilities omitted by catalog");
                }
            }
            return new ValidatedManifest(contractVersion, entryPoint, List.copyOf(manifestCaps));
        }
    }

    private JsonNode readJson(byte[] bytes) throws IOException {
        if (bytes.length > MAX_CATALOG_BYTES) {
            throw new IOException("Plugin document is too large");
        }
        JsonNode document = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(bytes);
        if (document == null || !document.isObject()) {
            throw new IOException("Plugin document is not a JSON object");
        }
        return document;
    }

    private static String text(JsonNode object, String key) {
        JsonNode value = object.path(key);
        return value.isTextual() ? value.textValue() : null;
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("JDK SHA-256 provider unavailable", error);
        }
    }
}
