package com.oriva.common;

import org.springframework.boot.info.BuildProperties;

import java.io.InputStream;
import java.util.Properties;

/**
 * 确定性服务端版本号解析器（v2.8 单一事实源，消除硬编码版本回退）：
 * <ol>
 *   <li>显式注入的 {@code oriva.version} 非空值（Docker ENV / 测试覆盖）；</li>
 *   <li>Spring {@link BuildProperties#getVersion()}；</li>
 *   <li>类路径 {@code META-INF/build-info.properties} 中的 {@code build.version}；</li>
 *   <li>{@link Package#getImplementationVersion()}；</li>
 *   <li>未打包裸单测环境回退安全开发哨兵 {@code "0.0.0-dev"}。</li>
 * </ol>
 */
public final class ServerVersionResolver {

    public static final String DEV_SENTINEL = "0.0.0-dev";
    private static final String BUILD_INFO_RESOURCE = "META-INF/build-info.properties";

    private ServerVersionResolver() {
    }

    public static String resolve(String explicitVersion, BuildProperties buildProperties) {
        return resolve(explicitVersion, buildProperties, ServerVersionResolver.class);
    }

    public static String resolve(String explicitVersion, BuildProperties buildProperties, Class<?> anchorClass) {
        if (explicitVersion != null && !explicitVersion.isBlank()) {
            return explicitVersion.trim();
        }
        if (buildProperties != null && buildProperties.getVersion() != null && !buildProperties.getVersion().isBlank()) {
            return buildProperties.getVersion().trim();
        }
        String fromClasspath = readBuildInfoFromClasspath(anchorClass);
        if (fromClasspath != null && !fromClasspath.isBlank()) {
            return fromClasspath.trim();
        }
        if (anchorClass != null && anchorClass.getPackage() != null) {
            String impl = anchorClass.getPackage().getImplementationVersion();
            if (impl != null && !impl.isBlank()) {
                return impl.trim();
            }
        }
        return DEV_SENTINEL;
    }

    private static String readBuildInfoFromClasspath(Class<?> anchorClass) {
        ClassLoader cl = anchorClass != null ? anchorClass.getClassLoader() : ServerVersionResolver.class.getClassLoader();
        if (cl == null) {
            cl = Thread.currentThread().getContextClassLoader();
        }
        if (cl == null) {
            return null;
        }
        try (InputStream in = cl.getResourceAsStream(BUILD_INFO_RESOURCE)) {
            if (in == null) {
                return null;
            }
            Properties props = new Properties();
            props.load(in);
            return props.getProperty("build.version");
        } catch (Exception ignored) {
            return null;
        }
    }
}
