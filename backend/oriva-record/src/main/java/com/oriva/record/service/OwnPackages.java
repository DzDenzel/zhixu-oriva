package com.oriva.record.service;

import java.util.Locale;

/**
 * 统一的自有应用包名判定规范（ADR-024 D3）：
 * 过滤主包与所有 QA/衍生调试包名变体，避免自应用出现在分心统计中。
 */
public final class OwnPackages {

    private OwnPackages() {
    }

    public static boolean isOwn(String packageName) {
        if (packageName == null) {
            return false;
        }
        String normalized = packageName.trim().toLowerCase(Locale.ROOT);
        return "com.oriva.app".equals(normalized)
                || "com.oriva.req044.qa".equals(normalized)
                || normalized.startsWith("com.oriva.app.")
                || "com.planlock.app".equals(normalized)
                || "com.planlock.req044.qa".equals(normalized)
                || normalized.startsWith("com.planlock.app.");
    }
}
