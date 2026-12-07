package com.oriva.common;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 三端一致的 SemVer 版本比较器（§1.2 契约）。
 */
public final class SemVerComparator {

    private static final Pattern SEMVER_PATTERN = Pattern.compile(
            "^v?(0|[1-9]\\d*)\\.(0|[1-9]\\d*)\\.(0|[1-9]\\d*)(?:-([0-9A-Za-z.-]{1,32}))?(?:\\+[0-9A-Za-z.-]{1,32})?$"
    );

    private SemVerComparator() {
    }

    public record ParsedVersion(int major, int minor, int patch, String prerelease) {
    }

    public static ParsedVersion parse(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        Matcher m = SEMVER_PATTERN.matcher(trimmed);
        if (!m.matches()) {
            return null;
        }
        try {
            int major = Integer.parseInt(m.group(1));
            int minor = Integer.parseInt(m.group(2));
            int patch = Integer.parseInt(m.group(3));
            String pre = m.group(4);
            if ("bridge".equals(pre)) {
                pre = null;
            }
            return new ParsedVersion(major, minor, patch, pre);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public static int compare(ParsedVersion a, ParsedVersion b) {
        int c = Integer.compare(a.major(), b.major());
        if (c != 0) return c;
        c = Integer.compare(a.minor(), b.minor());
        if (c != 0) return c;
        c = Integer.compare(a.patch(), b.patch());
        if (c != 0) return c;
        String pa = a.prerelease();
        String pb = b.prerelease();
        if (pa == null && pb == null) return 0;
        if (pa == null) return 1;
        if (pb == null) return -1;
        return comparePrerelease(pa, pb);
    }

    private static int comparePrerelease(String a, String b) {
        String[] segA = a.split("\\.", -1);
        String[] segB = b.split("\\.", -1);
        int min = Math.min(segA.length, segB.length);
        for (int i = 0; i < min; i++) {
            String sa = segA[i];
            String sb = segB[i];
            boolean numA = isNumeric(sa);
            boolean numB = isNumeric(sb);
            if (numA && numB) {
                int c = compareNumericStrings(sa, sb);
                if (c != 0) return c;
            } else if (numA) {
                return -1;
            } else if (numB) {
                return 1;
            } else {
                int c = sa.compareTo(sb);
                if (c != 0) return c;
            }
        }
        return Integer.compare(segA.length, segB.length);
    }

    private static boolean isNumeric(String s) {
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) return false;
        }
        return true;
    }

    private static int compareNumericStrings(String a, String b) {
        String sa = stripLeadingZeros(a);
        String sb = stripLeadingZeros(b);
        if (sa.length() != sb.length()) {
            return Integer.compare(sa.length(), sb.length());
        }
        return sa.compareTo(sb);
    }

    private static String stripLeadingZeros(String s) {
        int i = 0;
        while (i < s.length() - 1 && s.charAt(i) == '0') {
            i++;
        }
        return s.substring(i);
    }

    public static String evaluateComparison(String clientVersion, String minClientVersion,
                                            String recommendedClientVersion, String serverVersion) {
        ParsedVersion client = parse(clientVersion);
        ParsedVersion min = parse(minClientVersion);
        ParsedVersion rec = parse(recommendedClientVersion);
        ParsedVersion srv = parse(serverVersion);
        if (client == null) {
            return "UNKNOWN";
        }
        if (min != null && compare(client, min) < 0) {
            return "UPGRADE_REQUIRED";
        }
        if (srv != null && compare(client, srv) > 0) {
            return "SERVER_BEHIND";
        }
        if (rec != null && compare(client, rec) < 0) {
            return "UPDATE_AVAILABLE";
        }
        return "UP_TO_DATE";
    }
}
